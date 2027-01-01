(ns dao.sandbox.service
  "Backend C — session registry, Shibi bearer auth and every business op for
  the web IDE (docs/WEB.md §2C).

  State is a plain map `{:sessions {id session} :seq n}` owned by the caller
  (normally an atom). Every op is a pure function `[state' result-map]`:
  `result-map` is `{:status \"ok\" :data {..}}` or
  `{:status \"error\" :error \"..\" :code \"not_found\"|\"denied\"|..}`; the
  :data map mirrors the REST response body of §2.5 so the HTTP layer can
  forward it unchanged.

  A session is
    {:id \"s1\" :name \"Untitled\" :token \"<bearer>\" :sandbox <runtime sbx>
     :worker <isolation worker|nil> :worker-opts {:name :dir :memory-mb :timeout-ms}
     :created-at ms :last-touch ms :status \"open\"|\"closed\"|\"reclaimed\"
     :last-result {..}|nil :eval-output [line ..]}

  pyfront and isolation are resolved lazily with `requiring-resolve` so this
  namespace compiles (and the non-eval ops work) even while those modules are
  still being written; a missing module fails at call time, not at load time.

  Choicess documented in-line (see §2C \"document your choice\"):
  - `remainingMs` is measured against the lease's :lease/renewed-at +
    :lease/duration-ms at `now`; 0 whenever the lease is not granted (reclaimed,
    released, closed).
  - `op-output` returns the sandbox engine's captured lines (`runtime/output`)
    followed by the stdout lines accumulated from isolated evaluations
    (`:eval-output`), because in worker mode stdout lives in the child JVM."
  (:require [clojure.string :as str]
            [dao.sandbox.runtime :as rt]
            [dao.sandbox.yinbox :as box]
            [dao.sandbox.python :as py]
            [dao.sandbox.shibi :as shibi]
            [dao.sandbox.facts :as facts]
            [dao.sandbox.snapshot :as snap]
            [dao.sandbox.jing :as jing]
            [dao.sandbox.master :as master])
  (:import (java.util UUID)))

;; ---------------------------------------------------------------------------
;; contract constants

(def secret "dao-sandbox-dev-secret")

(def caps [:sandbox/read :sandbox/eval :sandbox/write :sandbox/snapshot :sandbox/lease])

(def ^:private caps-set (set caps))

(def ^:private worker-memory-mb 192)
(def ^:private worker-timeout-ms 3000)

;; Live-IDE lease defaults: 10 minutes of silence before a session is reclaimed,
;; with a 24h maximum tenure (the holder may renew until the cap). Callers may
;; override both in op-create's opts.
(def ^:private default-lease-duration-ms 600000)
(def ^:private default-lease-max-tenure-ms 86400000)

(defn initial-state
  "Fresh registry state: no sessions, sequence 0 (ids will be s1, s2, ...)."
  []
  {:sessions {} :seq 0})

;; ---------------------------------------------------------------------------
;; lazy sibling-module access (pyfront / isolation)

(defn- resolve-fn
  "Resolve dao.sandbox.<mod>/<fname> at call time, throwing a readable ex-info
  when the module is not on the classpath yet."
  [mod fname]
  (try
    (requiring-resolve (symbol (str "dao.sandbox." mod) (name fname)))
    (catch Throwable t
      (throw (ex-info (str "dao.sandbox." mod " is not available: "
                           (or (ex-message t) (str t)))
                      {:module mod :fn fname} t)))))

(defn- compile-script [code]
  ((resolve-fn "pyfront" "compile-script") code))

(defn- iso-start [opts]
  ((resolve-fn "isolation" "start") opts))

(defn- iso-eval! [worker req]
  ((resolve-fn "isolation" "eval!") worker req))

(defn- iso-stop! [worker]
  ((resolve-fn "isolation" "stop!") worker))

(defn- iso-info [worker]
  (try ((resolve-fn "isolation" "info") worker) (catch Throwable _ nil)))

(defn- iso-alive? [worker]
  (try (boolean ((resolve-fn "isolation" "alive?") worker))
       (catch Throwable _ false)))

;; ---------------------------------------------------------------------------
;; temporary escalation to a larger instance
;;
;; A run that exceeds the session's contract (turn timeout, 64 KiB output cap,
;; or a memory failure) is retried once on the next-larger contract from the
;; same provider. The larger worker is transient: it is started for that one
;; evaluation, its result is returned, and it is stopped immediately. The
;; session keeps its own contract, token and worker — the user never gets
;; access to the bigger instance (no token, no session fields, nothing to
;; reconnect to).

(def ^:private limit-error-re
  "Errors that mean the contract's resources were too small for this run."
  #"(?i)timeout after|output exceeds|outofmemory|out of memory|heap space|worker process exited unexpectedly")

(defn- limit-error?
  "True when a run failed because the instance's limits were exceeded."
  [msg]
  (boolean (and (string? msg) (re-find limit-error-re msg))))

(defn- contract-rank
  "Coarse size order for contracts: total memory then turn timeout, so
  nano < small < medium < large < max regardless of node prefix."
  [c]
  [(long (or (:memoryMb c) 0)) (long (or (:timeoutMs c) 0))])

(defn- current-contract
  "The catalogue entry for the session's contract id (nil when the provider
  catalogue no longer has it)."
  [s]
  (when-let [id (or (:contract s) (:contract-id s))]
    ((resolve-fn "contracts" "find-contract") id)))

(defn- next-larger-contract
  "The smallest catalogue contract strictly larger than `c` (by node, when a
  node label is known), or nil when `c` is already the largest."
  [s c]
  (try
    (let [cs (vec (:contracts ((resolve-fn "contracts" "catalogue"))))]
      ;; same node when the id is qualified ("mercury/small")
      (let [node (some-> (:contract s) str (str/split #"/") first)
            same (if (and node (> (count (str/split (str (:contract s)) #"/")) 1))
                   (filter #(str/starts-with? (str (:id %)) (str node "/")) cs)
                   cs)
            cur (contract-rank c)]
        (->> same
             (filter #(pos? (compare (contract-rank %) cur)))
             (sort-by contract-rank)
             first)))
    (catch Throwable _ nil)))

(defn- larger-contracts
  "All catalogue contracts strictly larger than `c`, smallest first, on the
  same node when the contract id is qualified (\"mercury/small\")."
  [s c]
  (try
    (let [cs (vec (:contracts ((resolve-fn "contracts" "catalogue"))))
          cid (str (:contract s))
          parts (str/split cid #"/")
          qualified? (> (count parts) 1)
          node (first parts)
          same (if qualified?
                 (filter #(str/starts-with? (str (:id %)) (str node "/")) cs)
                 cs)
          cur (contract-rank c)]
      (->> same
           (filter #(pos? (compare (contract-rank %) cur)))
           (sort-by contract-rank)
           vec))
    (catch Throwable _ [])))

(defn- escalate-run!
  "Run `code` on transient workers sized by the larger contracts, walking up
  the ladder until a run succeeds or the contracts run out. Each worker is
  started for one evaluation and stopped immediately; nothing persists on the
  session. Returns {:result <isolation result> :contract <id>} for the last
  attempt (best effort) or nil when no larger contract exists / no worker
  could start."
  [s code path]
  (let [c (current-contract s)
        ladder (when c (larger-contracts s c))]
    (when (seq ladder)
      (loop [cs ladder
             last-attempt nil]
        (if-let [bigger (first cs)]
          (let [id (str (:id s) "-esc-" (UUID/randomUUID))
                opts {:name id
                      :dir (str (System/getProperty "java.io.tmpdir") "/" id)
                      :memory-mb (long (or (:memoryMb bigger) (:memoryMb s) worker-memory-mb))
                      :timeout-ms (long (or (:timeoutMs bigger) (:timeoutMs s) worker-timeout-ms))}
                w (try (iso-start opts) (catch Throwable _ nil))
                res (when w
                      (try
                        (try (iso-eval! w {:source-path (or path "main.py") :expr (str code)})
                             (catch Throwable t
                               {:status :error :error (or (ex-message t) "escalated eval failed") :output []}))
                        (finally
                          (try (iso-stop! w) (catch Throwable _ nil)))))
                attempt {:result res :contract (:id bigger)}]
            ;; success, or a non-resource error (user bug) ends the walk
            (if (and res (or (= :ok (:status res))
                             (not (limit-error? (:error res)))))
              attempt
              (recur (next cs) attempt)))
          last-attempt)))))

;; ---------------------------------------------------------------------------
;; small helpers

(defn- now-ms [] (System/currentTimeMillis))

(defn- ok [data] {:status "ok" :data data})

(defn- err
  ([msg] {:status "error" :error msg})
  ([msg code] {:status "error" :error msg :code code}))

(def ^:private yin-unsupported-re
  "Yin.VM messages that mean the Python subset cannot compile/run the source
  (rather than a user bug like a NameError or a timeout)."
  ;; NB: only dao's own subset signal counts. "No Yin.VM module named 'os'"
  ;; is the module allowlist (modules.clj) and "No Yin.VM frontend for x.xyz"
  ;; is the extension check (languages.clj) — both are deliberate errors and
  ;; must NOT fall back to CPython.
  #"(?i)unsupported python feature")

(defn- yin-unsupported?
  "True when a Yin.VM evaluation error means the subset doesn't cover the
  program — the signal to fall back to CPython."
  [msg]
  (boolean (and (string? msg) (re-find yin-unsupported-re msg))))

(defn- norm-cap
  "Capability as a keyword; strings (\"sandbox/read\") are accepted too."
  [cap]
  (cond
    (keyword? cap) cap
    (string? cap) (keyword cap)
    :else nil))

(defn- bearer->token
  "Accept either a bearer string or an already-decoded token map."
  [bearer]
  (cond
    (map? bearer) bearer
    (string? bearer) (shibi/from-bearer bearer)
    :else nil))

(defn allows-bearer?
  "True iff `bearer` decodes to a token signed with `secret`, whose grantee is
  `id`, whose caps contain `cap`, and which is not expired at `now`."
  [bearer cap id now]
  (let [tok (bearer->token bearer)
        cap (norm-cap cap)]
    (boolean
     (and (map? tok)
          (some? cap)
          (shibi/verify tok secret)
          (= (:token/grantee tok) id)
          (shibi/allows? tok cap now secret)))))

(defn- session-of
  "Session map for id in state, or nil."
  [state id]
  (get-in state [:sessions id]))

(defn- check
  "Look up session `id` and authorize `bearer` for `cap` at `now`.
  Returns [session nil] or [nil error-result]."
  [state id bearer cap now]
  (let [s (session-of state id)]
    (cond
      (nil? s) [nil (err "no such session" "not_found")]
      (not (allows-bearer? bearer cap id now)) [nil (err "capability denied" "denied")]
      :else [s nil])))

(defn- cap-str
  "Keyword capability → its JSON string form (\"sandbox/read\")."
  [cap]
  (if-let [ns-part (namespace cap)]
    (str ns-part "/" (name cap))
    (name cap)))

(defn- value-text
  "Display text for an eval value: `(str v)` for scalars (numbers, strings,
  booleans), `(pr-str v)` otherwise (collections, closure descriptors, ...)."
  [v]
  (cond
    (nil? v) ""
    (or (number? v) (string? v) (boolean? v)) (str v)
    :else (pr-str v)))

(defn- eval-data
  "Normalize an isolation/compile result into the §2.5 eval response body."
  [res]
  (let [ok? (= :ok (:status res))
        value (when ok? (:value res))]
    (cond-> {:status (if ok? "ok" "error")
             :value value
             :valueText (when ok? (value-text value))
             :output (vec (or (:output res) []))
             :error (when-not ok? (or (:error res) "eval error"))
             :ms (long (or (:ms res) 0))}
      (:frame res) (assoc :frame (:frame res)))))

(defn- compile-error-text
  "Readable message for a pyfront/compile-script failure; prefixes the line
  number when the exception carries {:line n}."
  [^Throwable t]
  (let [d (ex-data t)
        msg (or (ex-message t) (str t))]
    (if-let [line (:line d)]
      (str "line " line ": " msg)
      msg)))

(defn- lease-info
  "Lease status at `now`: {:state \"granted\"|\"reclaimed\"|\"released\"|\"unknown\"
  :remainingMs n :unlimited bool}. remainingMs = max(0, renewed-at + duration-ms
  - now) when the lease is granted and time-bound; 0 otherwise. A lease with a
  nil duration (master-unlocked) is unlimited: :unlimited true, remainingMs 0."
  [sbx now]
  (let [st (rt/lease-state sbx now)
        l (get-in (:sandbox/lease-book sbx) [:leases (:sandbox/lease sbx)])
        dur (:lease/duration-ms l)
        renewed (:lease/renewed-at l)
        unlimited? (and (= "granted" st) (nil? dur))
        rem (if (and (= "granted" st) (some? dur) (some? renewed) (some? now))
              (max 0 (- (+ (long renewed) (long dur)) (long now)))
              0)]
    {:state (or st "unknown")
     :remainingMs (long rem)
     :windowMs (long (or dur 0))
     :unlimited unlimited?}))

(defn may-complete? [state sid bearer]
  (let [now (now-ms)
        [s error] (check state sid bearer :sandbox/write now)]
    (and (not error) (= "open" (:status s))
         (= "granted" (rt/lease-state (:sandbox s) now)))))

(defn summary
  "JSON-safe summary of a session at `now`:
  {:id :name :status :files [path ..] :lease {:state :remainingMs}
   :sandbox {:mode :memoryMb :timeoutMs}}."
  [session now]
  (let [sbx (:sandbox session)
        opts (or (:worker-opts session) {})
        winfo (when-let [w (:worker session)] (iso-info w))
        python? (and (= "open" (:status session))
                     (or (= :cpython (:runtime session)) (:python-active session)))
        mode (cond
               winfo (some-> (:mode winfo) name)
               (:worker session) "process"
               :else "stopped")]
    {:id (:id session)
     :name (:name session)
     :status (or (:status session) "open")
     :files (vec (:sandbox/file-order sbx))
     :lease (lease-info sbx now)
     :sandbox {:mode (cond python? "cpython" (= :yin (:runtime session)) (if (box/selected?) "python.box" "yin.vm") :else mode)
               :cpuCores (:cpuCores session 1) :storageMb (:storageMb session 64)
               :pythonActive (boolean (and (:python-active session) (= "open" (:status session))))
               :memoryMb (if python? 768 (long (or (:memoryMb session) (:memory-mb opts) worker-memory-mb)))
               :timeoutMs (if python? 10000 (long (or (:timeoutMs session) (:timeout-ms opts) worker-timeout-ms)))
               :contract (:contract session)
               :contractAddress (:contract-address session)
               :contractExpiresAt (:contract-expires-at session)
               :master (boolean (:master session))}}))

;; ---------------------------------------------------------------------------
;; lifecycle helpers

(defn- stop-worker!
  "Best-effort isolation/stop! of a session's worker (never throws)."
  [session]
  (py/stop! session)
  (when-let [w (:worker session)]
    (try (iso-stop! w) (catch Throwable _ nil)))
  nil)

(defn- close-sandbox
  "runtime/close if the sandbox is still open; never throws."
  [sbx]
  (try
    (if (= :open (:sandbox/status sbx)) (rt/close sbx) sbx)
    (catch Throwable _ sbx)))

(defn- reclaim-session
  "Kill the worker, close the sandbox and mark the session \"reclaimed\"."
  [s now]
  (stop-worker! s)
  (-> s
      (assoc :status "reclaimed"
             :sandbox (close-sandbox (:sandbox s))
             :worker nil
             :last-touch now)))

(defn- close-session
  "Stop the worker, close the sandbox and mark the session \"closed\"."
  [s now]
  (stop-worker! s)
  (-> s
      (assoc :status "closed"
             :sandbox (close-sandbox (:sandbox s))
             :worker nil
             :last-touch now)))

(defn- renew-quietly
  "Best-effort activity renewal: extend the lease to `now` via rt/renew-lease.
  Never throws; a refused renewal (lapsed/past-cap) returns the sandbox as-is."
  [sbx now]
  (try (rt/renew-lease sbx now) (catch Throwable _ sbx)))

(defn- gate
  "Open/lease gate for mutating operations. Returns
  {:state state' :session s' :error nil|result-map}. When the lease has lapsed
  at `now` the session is marked reclaimed and the error is
  \"sandbox reclaimed\"."
  [state s now]
  (let [st (:status s)]
    (cond
      (= "reclaimed" st) {:state state :error (err "sandbox reclaimed")}
      (= "closed" st) {:state state :error (err "sandbox closed")}
      (not= "open" st) {:state state :error (err (str "sandbox " st))}
      (not= "granted" (rt/lease-state (:sandbox s) now))
      (let [s' (reclaim-session s now)]
        {:state (assoc-in state [:sessions (:id s)] s')
         :error (err "sandbox reclaimed")})
      :else {:state state :session s :error nil})))

;; ---------------------------------------------------------------------------
;; list / create

(defn master-unlocked?
  "True when the request carries the development master key and the process
  has that key configured (DAO_SANDBOX_MASTER_KEY). The bearer proves the
  holder; `master` in the request body names the private key being entered.
  A matching private key unlocks unlimited tenure for the new session."
  [opts]
  (let [entered (or (:masterKey opts) (:master opts))]
    (master/unlocked? entered)))

(defn- unlimited-lease?
  [opts]
  (boolean (master-unlocked? opts)))

(defn op-create
  "Create a session: runtime sandbox + isolation worker + owner token (all caps,
  grantee = session id). opts: {:name \"Untitled\"} plus optional test-friendly
  :now, :lease-duration-ms, :lease-max-tenure-ms, :dir, and :masterKey (the
  development master private key; when it matches the configured key the
  session's lease never lapses or expires).
  Returns data {:id :name :token}."
  [state {:keys [name now lease-duration-ms lease-max-tenure-ms dir] :as opts}]
  (let [now (long (or now (now-ms)))
        seq' (inc (long (or (:seq state) 0)))
        id (str "s" seq')
        sname (if (str/blank? (str name)) "Untitled" (str name))
        base-dir (or dir (str (System/getProperty "java.io.tmpdir")
                              "/dao-sandbox-" id "-" now))
        mem-mb (long (or (:memoryMb opts) worker-memory-mb))
        turn-ms (long (or (:timeoutMs opts) worker-timeout-ms))
        worker-opts {:name id :dir base-dir
                     :memory-mb mem-mb :timeout-ms turn-ms}
        master? (unlimited-lease? opts)
        ;; A master-unlocked session carries no silence window and no tenure
        ;; cap — the lease layer reads nil as "never" (see dao.sandbox.lease).
        lease-dur (if master?
                    :none
                    (long (or (:ttlMs opts) lease-duration-ms default-lease-duration-ms)))
        lease-tenure (if master?
                       :none
                       (long (or lease-max-tenure-ms default-lease-max-tenure-ms)))
        cores (get opts :cpuCores 1)
        storage (get opts :storageMb 64)
        created (try
                  (py/validate! cores storage)
                  (let [sbx (rt/create {:name sname :owner id :dir base-dir :now now
                                        :lease-duration-ms lease-dur
                                        :lease-max-tenure-ms lease-tenure})
                        w (when-not (#{:cpython :yin} (:runtime opts)) (iso-start worker-opts))
                        tok (shibi/mint {:issuer "dao-sandbox"
                                         :grantee id
                                         :caps (set caps)
                                         :secret secret
                                         :expires-at nil})]
                    {:sbx sbx :worker w :token (shibi/bearer tok)})
                  (catch Throwable t {:error t}))]
    (if-let [t (:error created)]
      [state (err (str "could not create session: " (or (ex-message t) (str t))))]
      (let [s {:id id
               :name sname
               :token (:token created)
               :cpuCores cores :storageMb storage
               :memoryMb mem-mb :timeoutMs turn-ms
               :contract (:contract opts)
               :contract-address (:contract-address opts)
               :contract-expires-at (:contract-expires-at opts)
               :master (boolean master?)
               :runtime (:runtime opts)
               :python-name (str "dao-py-" (UUID/randomUUID))
               :sandbox (:sbx created)
               :worker (:worker created)
               :worker-opts worker-opts
               :created-at now
               :last-touch now
               :status "open"
               :last-result nil
               :config {:provider :ollama :base-url nil :api-key nil :model nil}
               :eval-output []}]
        [(-> state
             (assoc :seq seq')
             (assoc-in [:sessions id] s))
         (ok {:id id :name sname :token (:token s)})]))))

(defn- session-order
  "Numeric suffix of a session id (s1, s2, ... s10) for stable ordering."
  [s]
  (let [m (re-find #"\d+" (str (:id s)))]
    (if m (Long/parseLong m) 0)))

(defn op-list
  "All sessions as [{:id :name :status :files}], ordered by id."
  [state]
  [state
   (ok {:sessions
        (mapv (fn [s] {:id (:id s)
                       :name (:name s)
                       :status (or (:status s) "open")
                       :files (vec (:sandbox/file-order (:sandbox s)))})
              (sort-by session-order (vals (:sessions state))))})])

;; ---------------------------------------------------------------------------
;; read ops

(defn op-get
  "Session summary + :sources {path src} + :functions [{:name :params}].
  Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      (let [sbx (:sandbox s)
            fns (vec (rt/functions sbx))]
        [state (ok {:session (assoc (summary s now) :functions fns)
                    :sources (into {} (:sandbox/files sbx))
                    :functions fns})]))))

(defn op-get-file
  "Source of `path` in the session. Cap: :sandbox/read."
  [state id path bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      (let [path (str path)
            src (get (:sandbox/files (:sandbox s)) path)]
        (if (nil? src)
          [state (err "no such file" "not_found")]
          [state (ok {:path path :source src})])))))

(defn op-functions
  "Functions defined by the session's files. Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      [state (ok {:functions (vec (rt/functions (:sandbox s)))})])))

(def ^:private providers #{:ollama :openai :anthropic})

(def ^:private default-allowed-hosts
  "Hosts a completion endpoint may target. Ollama defaults to loopback; the
   cloud providers default to their own API host."
  {:ollama #{"127.0.0.1" "localhost" "::1"}
   :openai #{"api.openai.com"}
   :anthropic #{"api.anthropic.com"}})

(defn- allowed-completion-hosts
  "Per-provider set of hostnames a completion base-url may resolve to. The
   server administrator can extend a provider's set with the
   DAO_COMPLETION_ALLOW_<PROVIDER> environment variable (comma-separated
   hostnames, matched case-insensitively)."
  [provider]
  (let [defaults (get default-allowed-hosts provider #{})
        extra (->> (str/split (or (System/getenv (str "DAO_COMPLETION_ALLOW_"
                                                     (str/upper-case (name provider)))) "")
                             #",")
                   (remove str/blank?)
                   (map str/trim)
                   (map str/lower-case))]
    (into (set (map str/lower-case defaults)) extra)))

(defn- base-url-allowed?
  "True when `base-url` is blank (use the provider default) or an http(s) URL
   whose host is in the provider's allowlist. Prevents SSRF to arbitrary hosts."
  [provider base-url]
  (let [raw (str base-url)]
    (if (str/blank? raw)
      true
      (try
        (let [u (java.net.URI. raw)
              scheme (some-> (.getScheme u) str/lower-case)
              host (some-> (.getHost u) str/lower-case)]
          (and (contains? #{"http" "https"} scheme)
               (some? host)
               (contains? (allowed-completion-hosts provider) host)))
        (catch Exception _ false)))))

(defn- completion-config-public
  "The session's completion config without the secret api key."
  [s]
  (let [{:keys [provider base-url model]} (or (:config s) {})]
    {:provider (name (or provider :ollama))
     :baseUrl base-url
     :model model}))

(defn op-config-get
  "Completion provider config (never the api key). Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      [state (ok {:config (completion-config-public s)})])))

(defn op-config-set
  "Set the completion provider for this session: provider ∈ ollama|openai|
   anthropic, optional base-url (self-provided endpoint), api-key and model.
   The key is held in memory only and never returned. Cap: :sandbox/write."
  [state id bearer provider base-url api-key model]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/write now)
        p (some-> provider str str/lower-case keyword)
        existing-key (get-in s [:config :api-key])
        merged-key (if (str/blank? (str api-key)) existing-key api-key)]
    (cond
      error [state error]
      (not (contains? providers p))
      [state (err (str "provider must be one of ollama, openai, anthropic; got " provider))]
      (not (base-url-allowed? p base-url))
      [state (err (str "base-url host is not allowed for " (name p) "; see DAO_COMPLETION_ALLOW_" (str/upper-case (name p))))]
      (and (#{:openai :anthropic} p) (str/blank? (str merged-key)))
      [state (err (str p " requires an api key"))]
      :else
      (let [s' (assoc s :config {:provider p
                                 :base-url (when (seq (str base-url)) (str base-url))
                                 :api-key merged-key
                                 :model (when (seq (str model)) (str model))})]
        [(assoc-in state [:sessions id] s')
         (ok {:config (completion-config-public s')})]))))

(defn completion-config
  "Resolve the session's completion config (for the /complete route)."
  [session]
  (or (:config session) {:provider :ollama :base-url nil :api-key nil :model nil}))

(defn completion-config-for
  "Completion config of session `id` (already-authenticated helper for routes)."
  [state id]
  (completion-config (get-in state [:sessions id])))

(defn op-snapshots
  "Snapshots recorded in the sandbox fact log: [{:hash :at :size}], oldest
  first. `:at` is the manifest's :created-at, `:size` the stored byte count.
  Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      (let [sbx (:sandbox s)
            store (:sandbox/jing sbx)
            hashes (distinct (map :v (facts/by-attr (:sandbox/facts sbx) :snapshot/hash)))]
        [state
         (ok {:snapshots
              (vec (keep (fn [h]
                           (when (string? h)
                             (let [m (try (snap/manifest store h) (catch Throwable _ nil))
                                   bs (try (jing/get-bytes store h) (catch Throwable _ nil))]
                               (when (or m bs)
                                 {:hash h
                                  :at (:created-at m)
                                  :size (if bs (alength ^bytes bs) 0)}))))
                         hashes))})]))))

(defn op-lease
  "Current lease state: {:state :remainingMs}. Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      [state (ok (lease-info (:sandbox s) now))])))

(defn op-output
  "Captured stdout: sandbox-engine lines followed by lines accumulated from
  isolated evals. Cap: :sandbox/read."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/read now)]
    (if error
      [state error]
      (let [sbx (:sandbox s)
            lines (vec (concat (try (rt/output sbx) (catch Throwable _ []))
                               (:eval-output s)))]
        [state (ok {:output lines})]))))

;; ---------------------------------------------------------------------------
;; write ops

(defn op-put-file
  "Add/replace a Python file. Cap: :sandbox/write."
  [state id path source bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/write now)
        p (some-> path str)]
    (cond
      error [state error]
      (or (nil? p) (str/blank? p)) [state (err "path required")]
      (or (str/includes? p "..") (str/starts-with? p "/")) [state (err "invalid path")]
      :else
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (let [sbx0 (renew-quietly (:sandbox session) now)
                sbx' (try (rt/put-file sbx0 p (str (or source "")))
                          (catch Throwable t {:put-file-error t}))]
            (if (:put-file-error sbx')
              [state (err (str "could not write file: "
                               (or (ex-message (:put-file-error sbx')) "error")))]
              [(assoc-in state [:sessions id]
                         (assoc session :sandbox sbx' :last-touch now))
               (ok {:path p})])))))))

(defn op-delete-file
  "Delete a file from the session. Cap: :sandbox/write."
  [state id path bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/write now)
        p (some-> path str)]
    (cond
      error [state error]
      (or (nil? p) (str/blank? p)) [state (err "path required")]
      (or (str/includes? p "..") (str/starts-with? p "/")) [state (err "invalid path")]
      :else
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (let [sbx' (try (rt/delete-file (:sandbox session) p)
                          (catch Throwable t {:delete-file-error t}))]
            (if (:delete-file-error sbx')
              [state (err (str "could not delete file: "
                               (or (ex-message (:delete-file-error sbx')) "error")))]
              [(assoc-in state [:sessions id]
                         (assoc session :sandbox sbx' :last-touch now))
               (ok {:path p})])))))))

(defn op-rename-file
  "Rename a file path -> new-path. Cap: :sandbox/write."
  [state id path new-path bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/write now)
        p (some-> path str)
        np (some-> new-path str)]
    (cond
      error [state error]
      (or (nil? p) (str/blank? p)) [state (err "path required")]
      (or (nil? np) (str/blank? np)) [state (err "new path required")]
      (or (str/includes? p "..") (str/starts-with? p "/")
          (str/includes? np "..") (str/starts-with? np "/"))
      [state (err "invalid path")]
      (and (not= p np) (contains? (:sandbox/files (:sandbox s)) np))
      [state (err "a file with that name already exists" "conflict")]
      :else
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (let [sbx' (try (rt/rename-file (:sandbox session) p np)
                          (catch Throwable t {:rename-file-error t}))]
            (if (:rename-file-error sbx')
              [state (err (str "could not rename file: "
                               (or (ex-message (:rename-file-error sbx')) "error")))]
              [(assoc-in state [:sessions id]
                         (assoc session :sandbox sbx' :last-touch now))
               (ok {:path np})])))))))

(defn op-snapshot
  "Snapshot the sandbox manifest. Cap: :sandbox/snapshot. Data {:hash :size}."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/snapshot now)]
    (if error
      [state error]
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (let [res (try
                      (let [[sbx' r] (rt/snapshot! (renew-quietly (:sandbox session) now))]
                        {:sbx sbx' :r r})
                      (catch Throwable t {:error t}))]
            (if-let [t (:error res)]
              [state (err (str "snapshot failed: " (or (ex-message t) (str t))))]
              [(assoc-in state [:sessions id]
                         (assoc session :sandbox (:sbx res) :last-touch now))
               (ok {:hash (:snapshot/hash (:r res))
                    :size (:snapshot/size (:r res))})])))))))

(defn op-restore
  "Restore snapshot `hash` into the sandbox. Cap: :sandbox/snapshot.
  Data {:restored true :hash hash}."
  [state id hash bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/snapshot now)]
    (if error
      [state error]
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (if (str/blank? (str hash))
            [state (err "hash required")]
            (let [res (try
                        (let [[sbx' r] (rt/restore (renew-quietly (:sandbox session) now) (str hash))]
                          {:sbx sbx' :r r})
                        (catch Throwable t {:error t}))]
              (if-let [t (:error res)]
                [state (err (str "restore failed: " (or (ex-message t) (str t))))]
                [(assoc-in state [:sessions id]
                           (assoc session :sandbox (:sbx res) :last-touch now))
                 (ok {:restored true :hash (or (:snapshot/hash (:r res)) (str hash))})]))))))))

;; ---------------------------------------------------------------------------
;; eval / run

(defn- do-eval
  "Shared body of op-eval / op-run: gate on open+lease, compile, run in the
  session worker, update state."
  [state s code path now]
  (let [{:keys [state session error]} (gate state s now)]
    (if error
      [state error]
      (let [s (update session :sandbox renew-quietly now)]
        (cond
          (= :yin (:runtime s))
          (let [worker (or (:worker s) (iso-start (:worker-opts s)))
                isolated? (= :process (:mode worker))
                result (if isolated?
                         (iso-eval! worker {:source-path (or path "main.py") :expr (str code)})
                         {:status :error :error "Yin.VM worker unavailable; refusing in-process execution"})
                ;; The Yin.VM Python subset is deliberately small (no loops,
                ;; no list/tuple literals, only math/tkinter). Rather than
                ;; failing the run, anything the subset cannot compile falls
                ;; back to CPython; the session then stays on CPython.
                fallback? (and (= :error (:status result))
                               (yin-unsupported? (:error result)))
                ;; Out of resources for this contract (turn timeout, 64 KiB
                ;; output cap, dead worker): retry the same source once on the
                ;; next-larger contract. That worker is transient —
                ;; :escalated in the response says so, and nothing on the
                ;; session points at it afterwards.
                escalated? (and (= :error (:status result))
                                (not fallback?)
                                (limit-error? (:error result)))
                [s' data]
                (cond
                  fallback?
                  ;; On fallback this run is evaluated with CPython and the
                  ;; session records :runtime :cpython so later runs skip Yin.
                  (let [s0 (assoc s :python-name (or (:python-name s)
                                                     (str "dao-py-" (UUID/randomUUID))))
                        [s1 res] (py/evaluate s0 (str code) path)
                        out (vec (or (:output res) []))]
                    [(-> s1 (assoc :runtime :cpython
                                   :last-touch now
                                   :last-result (eval-data res)
                                   :fallback-from (or (:fallback-from s1) :yin))
                         (update :eval-output #(into (vec %) out)))
                     (assoc (eval-data res) :runtime "cpython")])

                  escalated?
                  (if-let [{:keys [result contract]} (escalate-run! s (str code) path)]
                    (let [d0 (eval-data result)
                          d (assoc d0
                                   :escalated {:temporary true
                                               :from (or (:contract s) "default")
                                               :to (or contract "larger")})]
                      [(-> s (assoc :last-touch now :last-result d)
                           (update :eval-output #(vec (take-last 512 (concat % (:output d))))))
                       d])
                    (let [d (eval-data result)]
                      [(-> s (assoc :last-touch now :last-result d)
                           (cond-> isolated? (assoc :worker worker))
                           (update :eval-output #(vec (take-last 512 (concat % (:output d))))))
                       d]))

                  :else
                  (let [d (eval-data result)]
                    [(-> s (assoc :last-touch now :last-result d)
                         (cond-> isolated? (assoc :worker worker))
                         (update :eval-output #(vec (take-last 512 (concat % (:output d))))))
                     d]))]
            [(assoc-in state [:sessions (:id s)] (assoc s' :id (:id s))) (ok data)])

          (= path "requirements.txt") [state (err "Run a Python file instead of requirements.txt")]
          (py/needed? s (str code))
          (let [[s' res] (py/evaluate s (str code) path)
                data (eval-data res)
                updated (-> s' (assoc :last-touch now :last-result data)
                            (update :eval-output #(into (vec %) (:output data))))]
            [(assoc-in state [:sessions (:id s)] updated) (ok data)])
          (:worker s)
          (let [w (:worker s)
                compiled (try
                           {:value (compile-script (str code))}
                           (catch Throwable t {:error t}))]
            (if-let [t (:error compiled)]
              [(assoc-in state [:sessions (:id s)] (assoc s :last-touch now))
               (ok (eval-data {:status :error
                               :error (compile-error-text t)
                               :output []
                               :ms 0}))]
              (let [defs (vec (concat (:sandbox/defs (:sandbox s))
                                      (:defs (:value compiled))))
                    expr (:expr (:value compiled))
                    t0 (now-ms)
                    res (try
                          (iso-eval! w {:defs defs
                                        :expr expr
                                        :timeout-ms (long (or (get-in s [:worker-opts :timeout-ms])
                                                              worker-timeout-ms))})
                          (catch Throwable t
                            {:status :error
                             :error (str "eval failed: " (or (ex-message t) (str t)))
                             :output []
                             :ms (- (now-ms) t0)}))
                    ms (long (or (:ms res) (- (now-ms) t0)))
                    data (eval-data (assoc res :ms ms))
                    out (vec (or (:output data) []))
                    s' (-> s
                           (assoc :last-touch now
                                  :last-result data
                                  :eval-output (into (vec (:eval-output s)) out)))]
                [(assoc-in state [:sessions (:id s')] s') (ok data)])))
          :else [state (err "no worker for session")])))))

(defn op-eval
  "Compile `code` with pyfront/compile-script and evaluate it in the session's
  isolation worker with the sandbox's defs. Cap: :sandbox/eval.
  Denies with \"sandbox reclaimed\" once the lease has lapsed.
  Data: {:status :value :valueText :output :error :ms}."
  ([state id code bearer] (op-eval state id code bearer nil))
  ([state id code bearer path]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/eval now)]
    (if error
      [state error]
      (do-eval state s code (when (= :yin (:runtime s)) path) now)))))

(defn op-run
  "Read file `path` and evaluate its source. Cap: :sandbox/eval."
  [state id path bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/eval now)]
    (if error
      [state error]
      (let [src (get (:sandbox/files (:sandbox s)) (str path))]
        (if (nil? src)
          [state (err "no such file" "not_found")]
          (do-eval state s src (str path) now))))))

;; ---------------------------------------------------------------------------
;; share / renew / close

(defn- caps-seq
  "Requested caps normalized to keywords; nil/empty defaults to read-only."
  [requested]
  (let [cs (or (seq requested) [:sandbox/read])]
    (mapv norm-cap cs)))

(defn op-share
  "Attenuate the presented token into a share token scoped to this session:
  grantee = session id, caps ⊆ requested caps (never wider than the presented
  token), optional ttl-seconds -> expires-at (+ now (* 1000 ttl)). Cap:
  :sandbox/lease (only the owner — or a token holding lease — may share).
  Data {:token \"<bearer>\" :caps [\"sandbox/read\" ..]}."
  [state id {:keys [caps ttl-seconds]} bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/lease now)]
    (if error
      [state error]
      (let [tok (bearer->token bearer)
            req (caps-seq caps)]
        (cond
          (some nil? req)
          [state (err "invalid capability")]

          (seq (remove caps-set req))
          [state (err (str "unknown capability: "
                           (name (first (remove caps-set req)))))]

          (seq (remove (:token/caps tok) req))
          [state (err "cannot grant capabilities beyond the presented token" "denied")]

          :else
          (let [ttl (some-> ttl-seconds long)
                exp (when (and ttl (pos? ttl)) (+ now (* 1000 ttl)))
                base (assoc tok
                            :token/id (str "tok-" (UUID/randomUUID))
                            :token/grantee id
                            :token/expires-at exp)
                shared (shibi/attenuate base (set req) secret)
                out-caps (vec (sort (map cap-str (:token/caps shared))))]
            [state (ok {:token (shibi/bearer shared) :caps out-caps})]))))))

(defn op-renew
  "Renew the session lease at now (no-op past the lease cap). Cap:
  :sandbox/lease. Data {:lease {:state :remainingMs}}."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/lease now)]
    (if error
      [state error]
      (let [{:keys [state session error]} (gate state s now)]
        (if error
          [state error]
          (let [sbx' (try (rt/renew-lease (:sandbox session) now)
                          (catch Throwable _ (:sandbox session)))
                s' (assoc session :sandbox sbx' :last-touch now)
                st (rt/lease-state sbx' now)]
            (if (= "granted" st)
              [(assoc-in state [:sessions id] s')
               (ok {:lease (lease-info sbx' now)})]
              (let [s'' (reclaim-session s' now)]
                [(assoc-in state [:sessions id] s'')
                 (err "sandbox reclaimed")]))))))))

(defn op-close
  "Close the session: stop the worker, close the runtime sandbox, status
  \"closed\". Cap: :sandbox/lease. Data {:closed true}."
  [state id bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/lease now)]
    (if error
      [state error]
      (if (= "closed" (:status s))
        [state (ok {:closed true})]
        [(assoc-in state [:sessions id] (close-session s now))
         (ok {:closed true})]))))

;; ---------------------------------------------------------------------------
;; sweeper

(defn sweep!
  "Judge every open session's lease at `now`. Sessions whose lease has been
  reclaimed are reclaimed for real: isolation/stop! the worker, runtime/close
  the sandbox, status \"reclaimed\". Pure: returns state'."
  [state now]
  (let [now (long (or now (now-ms)))]
    (reduce-kv
     (fn [st id s]
       (if (and (= "open" (or (:status s) "open"))
                (try (= "reclaimed" (rt/lease-state (:sandbox s) now))
                     (catch Throwable _ false)))
         (assoc-in st [:sessions id] (reclaim-session s now))
         st))
     state
     (:sessions state))))

(defn shutdown! [state-atom]
  (locking state-atom
    (doseq [s (vals (:sessions @state-atom)) :when (= "open" (:status s))]
      (stop-worker! s))))

(defn start-sweeper!
  "Start a daemon thread calling (swap! state-atom sweep! (System/currentTimeMillis))
  every interval-ms. Returns an idempotent stop-fn that interrupts the thread."
  [state-atom interval-ms]
  (let [stopped (atom false)
        interval (max 20 (long (or interval-ms 1000)))
        ^Thread t (Thread.
                   (fn []
                     (while (not @stopped)
                       (try
                         (Thread/sleep interval)
                         (when-not @stopped
                           (locking state-atom (swap! state-atom sweep! (System/currentTimeMillis))))
                         (catch InterruptedException _ nil)
                         (catch Throwable _ nil))))
                   "dao-sandbox-sweeper")]
    (.setDaemon t true)
    (.start t)
    (fn stop-sweeper []
      (reset! stopped true)
      (.interrupt t)
      (try (.join t 500) (catch InterruptedException _ nil))
      nil)))

;; ---------------------------------------------------------------------------
;; terminal -------------------------------------------------------------------

(def ^:private no-sandbox-msg "run a Python file first to start the sandbox")

(defn- term-container
  "The session's terminal container name, or nil when there is no live
  container to talk to: the session must be open, have a :python-name and a
  session that never ran (:python-active falsey) has no container yet."
  [s]
  (let [nm (:python-name s)]
    (when (and (= "open" (or (:status s) "open"))
               (string? nm) (not (str/blank? nm))
               (true? (boolean (:python-active s))))
      nm)))

(defn- safe-term-call
  "Call the terminal facade function `fname` with `req`; never throws. A
  missing dao.sandbox.term (or any controller failure) becomes a clean
  {:status :error :error \"..\"} map."
  [fname req]
  (try
    ((requiring-resolve (symbol "dao.sandbox.term" (name fname))) req)
    (catch Throwable t
      {:status :error
       :error (str "terminal controller: " (or (ex-message t) (str t)))})))

(defn op-terminal
  "Run one shell line in the session's container. Cap :sandbox/eval (owner or a
   shared eval token). Does not start the container: a session that has never
   run has no container yet -> error \"run a Python file first to start the sandbox\"."
  [state id command cwd bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/eval now)]
    (if error
      [state error]
      (let [nm (term-container s)
            cur-cwd (or (:term-cwd s) "/work")]
        (if-not nm
          [state (err (if (= :yin (:runtime s)) "Shell and pip are unavailable on Yin.VM" no-sandbox-msg))]
          (let [cmd (some-> command str)
                res (if (str/blank? cmd)
                      {:status :error :error "command is required" :exit-code 126
                       :cwd cur-cwd :stdout "" :stderr "" :timed-out false :ms 0}
                      (safe-term-call "exec!"
                                      {:name nm
                                       :command cmd
                                       :cwd (or (not-empty (some-> cwd str)) cur-cwd)
                                       :timeout 15}))
                ok? (= :ok (:status res))
                cwd' (or (:cwd res) cur-cwd)
                s' (cond-> (assoc s :last-touch now)
                     ok? (assoc :term-cwd cwd'))]
            [(assoc-in state [:sessions id] s')
             (if ok?
               (ok {:stdout (or (:stdout res) "")
                    :stderr (or (:stderr res) "")
                    :exitCode (long (or (:exit-code res) 0))
                    :cwd cwd'
                    :timedOut (boolean (:timed-out res))
                    :ms (long (or (:ms res) 0))})
               (merge (err (or (:error res) "terminal command failed"))
                      {:data {:exitCode (long (or (:exit-code res) 126))
                              :cwd cwd'
                              :stdout (or (:stdout res) "")
                              :stderr (or (:stderr res) "")
                              :timedOut (boolean (:timed-out res))}}))]))))))

(defn- merge-packages
  "Append `new` onto `old` keeping first-seen order, without duplicates."
  [old new]
  (vec (distinct (concat (or old []) new))))

(defn op-install-packages
  "pip install packages into the session's /deps/site; records :python-packages.
   Cap :sandbox/eval."
  [state id packages bearer]
  (let [now (now-ms)
        [s error] (check state id bearer :sandbox/eval now)]
    (if error
      [state error]
      (let [nm (term-container s)
            pkgs (vec (or packages []))]
        (if-not nm
          [state (err (if (= :yin (:runtime s)) "Shell and pip are unavailable on Yin.VM" no-sandbox-msg))]
          (if (empty? pkgs)
            [state (err "packages is required")]
            (let [res (safe-term-call "install!" {:name nm :packages pkgs})
                  ok? (= :ok (:status res))
                  installed (vec (or (:installed res) []))
                  s' (cond-> (assoc s :last-touch now)
                       ok? (assoc :python-packages
                                  (merge-packages (:python-packages s) installed)))]
              [(assoc-in state [:sessions id] s')
               (if ok?
                 (ok {:packages (vec (or (:packages res) pkgs))
                      :installed installed
                      :stdout (or (:stdout res) "")
                      :exitCode (long (or (:exit-code res) 0))})
                 (err (or (:error res) "package install failed")))])))))))