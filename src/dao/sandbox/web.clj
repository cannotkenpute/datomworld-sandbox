(ns dao.sandbox.web
  "Backend D — HTTP boundary for the dao.sandbox web IDE (docs/WEB.md §2D, §2.5).

   A thin http-kit server: static files out of `resources/public/` plus a JSON
   REST surface that delegates every business op to `dao.sandbox.service`
   (§2C). This namespace holds no domain state of its own — the only state is
   the `:state` atom handed in (or created) by `start!`, shared with the
   service and the lease sweeper.

     (start! {:port 8080}) -> {:port .. :state <atom> :server <HttpServer>
                               :stop-fn .. :sweeper <stop-fn|nil>}
     (stop! server)        -> :stopped
     (-main [port])        ; start, print local URL, block forever

   AUTH (dev-grade, documented): `Authorization: Bearer <token>` or `?token=`.
   The bearer string is passed through to the service untouched; the service
   verifies it with Shibi and enforces capabilities. This layer only maps a
   service failure onto an HTTP status:
     denied / forbidden / bad token  -> 403 {\"status\":\"error\",
                                               \"error\":\"capability denied\",
                                               \"code\":\"denied\"}
     no such session / not found      -> 404 {\"status\":\"error\",
                                               \"error\":\"no such session\",
                                               \"code\":\"not_found\"}
     other service failure            -> 400 bad_request
     service ns missing / not loaded  -> 503 unavailable
   Eval and run are the exception: an evaluation that ran and failed is a
   *200* whose body carries `\"status\":\"error\"` (§2.5 eval row) — only
   auth/session failures get 403/404. `:status` in an eval body is the eval's
   own outcome, not the envelope.

   SERVICE LOOKUP: `dao.sandbox.service` is written concurrently by another
   agent, so its vars are resolved at call time with `requiring-resolve`
   (see `svc`). That keeps static serving, `/api/health` and the 404/405/400
   paths working even if the service namespace is absent or fails to load;
   session routes then answer 503 `{\"status\":\"error\",
   \"error\":\"service unavailable\",\"code\":\"unavailable\"}` instead of
   taking the whole server down.

   STATIC: `GET /` -> `public/index.html`; `GET /<path>` -> classpath resource
   `public/<path>`. Paths are percent-decoded, then rejected unless every
   segment is non-empty and neither `.` nor `..`; backslashes, control chars
   and leading slashes are rejected too, so `..` can never escape the root.
   `:public-dir` (an extra, test/dev-only option on `start!`) serves the same
   way from a plain directory instead of the classpath. JS/CSS get
   `Cache-Control: no-store` (dev); all other statics are cacheable.
   Missing static or unknown `/api/...` route -> 404 JSON not_found."
  (:require
    [clojure.data.json :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [dao.sandbox.serve :as serve]
    [dao.sandbox.completion :as completion]
    [dao.sandbox.contracts :as contracts]
    [dao.sandbox.master :as master]
    [dao.sandbox.vault :as vault]
    [dao.sandbox.yinbox :as yinbox]
    [org.httpkit.server :as http])
  (:import
    (java.io ByteArrayOutputStream File InputStream)
    (java.nio.charset StandardCharsets))
  (:gen-class))


;; =============================================================================
;; Tunables
;; =============================================================================

(def default-port 8080)

(def ^:private default-ip "127.0.0.1")

(def ^:private default-sweeper-ms 1000)

(def ^:private max-body-bytes (* 2 1024 1024))

(def ^:private json-content-type "application/json; charset=utf-8")


;; =============================================================================
;; Small utilities
;; =============================================================================

(defn- status-str
  "Keyword/nil/string -> lowercase string (or nil)."
  [s]
  (cond
    (nil? s) nil
    (keyword? s) (name s)
    :else (str s)))

(defn- jkey
  "A map key as the JSON object key it should become. Namespaced keywords keep
   their namespace (`:snapshot/hash` -> \"snapshot/hash\")."
  [k]
  (cond
    (keyword? k) (if-let [ns (namespace k)] (str ns "/" (name k)) (name k))
    (symbol? k) (str k)
    :else (str k)))

(defn- jsonify
  "Deep-walk `x` into JSON-safe data: keyword keys/values become strings,
   sets/seqs become vectors, anything unknown becomes its `str`."
  [x]
  (cond
    (nil? x) nil
    (keyword? x) (jkey x)
    (symbol? x) (str x)
    (string? x) x
    (boolean? x) x
    (number? x) (let [d (double x)]
                  (if (or (Double/isNaN d) (Double/isInfinite d)) (str x) x))
    (map? x) (into (array-map) (map (fn [[k v]] [(jkey k) (jsonify v)])) x)
    (or (sequential? x) (set? x)) (mapv jsonify x)
    :else (str x)))

(defn- json-response
  ([body] (json-response 200 body))
  ([status body]
   {:status status
    :headers {"Content-Type" json-content-type
              "Cache-Control" "no-store"}
    :body (json/write-str (jsonify body))}))

(defn- err-response
  "The §2.5 error envelope: {\"status\":\"error\",\"error\":msg,\"code\":code}."
  [status code message]
  (json-response status {"status" "error" "error" message "code" code}))

(defn- method-not-allowed []
  (err-response 405 "method_not_allowed" "method not allowed"))

(defn- not-found []
  (err-response 404 "not_found" "not found"))

(defn- unavailable []
  (err-response 503 "unavailable" "service unavailable"))


;; =============================================================================
;; Percent decoding + query strings
;; =============================================================================

(defn- hex-digit [b]
  (let [c (char b)]
    (cond
      (<= (int \0) (int c) (int \9)) (- (int c) (int \0))
      (<= (int \a) (int c) (int \f)) (+ 10 (- (int c) (int \a)))
      (<= (int \A) (int c) (int \F)) (+ 10 (- (int c) (int \A)))
      :else nil)))

(defn- pct-decode
  "Percent-decode a UTF-8 string. Unlike java.net.URLDecoder this never turns
   `+` into a space (that rule belongs to form-encoded query strings only — use
   `form-decode` for those). Invalid escapes are kept literally."
  [^String s]
  (if (or (nil? s) (not (str/includes? s "%")))
    (or s "")
    (let [^bytes bs (.getBytes s StandardCharsets/UTF_8)
          out (ByteArrayOutputStream.)
          n (alength bs)]
      (loop [i 0]
        (when (< i n)
          (let [b (aget bs i)]
            (if (and (= 37 b) (<= (+ i 2) (dec n)))
              (let [hi (hex-digit (aget bs (inc i)))
                    lo (hex-digit (aget bs (+ i 2)))]
                (if (and hi lo)
                  (do (.write out (int (+ (* 16 hi) lo))) (recur (+ i 3)))
                  (do (.write out (int b)) (recur (inc i)))))
              (do (.write out (int b)) (recur (inc i)))))))
      (String. (.toByteArray out) StandardCharsets/UTF_8))))

(defn- form-decode
  "Query-string decoding: `+` is a space, then percent-decoding."
  [s]
  (pct-decode (str/replace (or s "") "+" " ")))

(defn- parse-query
  "Query string -> {\"k\" \"v\"}. First occurrence wins; no value -> \"\"."
  [qs]
  (if (str/blank? qs)
    {}
    (reduce (fn [m pair]
              (let [[k v] (str/split pair #"=" 2)
                    k (form-decode k)]
                (if (or (str/blank? k) (contains? m k))
                  m
                  (assoc m k (form-decode (or v ""))))))
            {}
            (str/split qs #"&"))))

(defn- token-of
  "Bearer token from `Authorization: Bearer <t>` or `?token=<t>` (header wins).
   Returns nil when neither is present/non-blank."
  [req]
  (let [hdr (or (get-in req [:headers "authorization"])
                (get-in req [:headers "Authorization"]))
        from-header (when (string? hdr)
                      (second (re-find #"(?i)^\s*bearer\s+(\S+)\s*$" hdr)))
        from-query (get (parse-query (:query-string req)) "token")]
    (cond
      (not (str/blank? from-header)) from-header
      (not (str/blank? from-query)) from-query
      :else nil)))

(def ^:private sandbox-key-header "x-sandbox-key")

(defn- key-of
  "The AES-256 file-vault key from the `X-Sandbox-Key` request header: 32 bytes
   decoded from base64, or nil when the header is absent/blank/not a 32-byte
   key. Never throws."
  [req]
  (let [raw (or (get-in req [:headers sandbox-key-header])
                (get-in req [:headers "X-Sandbox-Key"]))]
    (when (and (string? raw) (not (str/blank? raw)))
      (vault/parse-key raw))))

(defn- vault-safe
  "Run a vault write/delete op, swallowing any failure: the vault is the durable
   sealed copy, but a vault hiccup must never fail the running session (which
   already has the file in RAM)."
  [f & args]
  (try (apply f args) (catch Throwable _ nil)))


;; =============================================================================
;; Request body
;; =============================================================================

(defn- read-body-str
  "The request body as a UTF-8 string (\"\" when empty)."
  [req]
  (let [b (:body req)]
    (cond
      (nil? b) ""
      (string? b) b
      (instance? InputStream b) (slurp ^InputStream b :encoding "UTF-8")
      :else (str b))))

(defn- json-body
  "Parse the body as a JSON object. Empty body -> {}. Returns {:body m} or
   {:error \"invalid json\"} (or {:error \"body too large\"}).
   Never throws."
  [req]
  (let [declared (some-> (get-in req [:headers "content-length"]) str Long/parseLong)]
    (cond
      (and declared (> declared max-body-bytes))
      {:error "body too large"}

      :else
      (let [s (read-body-str req)]
        (cond
          (str/blank? s) {:body {}}
          (> (count s) max-body-bytes) {:error "body too large"}
          :else (try
                  (let [v (json/read-str s :key-fn keyword)]
                    (if (map? v) {:body v} {:error "invalid json"}))
                  (catch Exception _
                    {:error "invalid json"})))))))


;; =============================================================================
;; Service access (resolved at call time — see ns docstring)
;; =============================================================================

(defn- svc
  "Resolve `dao.sandbox.service/<sym>` now. nil when the service namespace is
   missing or failed to load."
  [sym]
  (try
    (requiring-resolve (symbol "dao.sandbox.service" (name sym)))
    (catch Throwable _ nil)))

(defn service-available?
  "True when `dao.sandbox.service` can be loaded. Handy for tests / callers that
   want to report why session routes answer 503."
  []
  (boolean (svc 'initial-state)))

(defn- initial-state []
  (if-let [f (svc 'initial-state)]
    (try (f) (catch Throwable _ {:sessions {} :seq 0}))
    {:sessions {} :seq 0}))

(defn- start-sweeper
  "Start the service's lease sweeper; nil when the service is unavailable."
  [state-atom interval-ms]
  (if-let [f (svc 'start-sweeper!)]
    (try (f state-atom interval-ms) (catch Throwable _ nil))
    nil))

(defn- service-call
  "Run one service op against the shared state atom. Service ops have the
   §2C shape `(fn [state ...] -> [state' result])`; `result` is the result-map
   `{:status \"ok\"|\"error\" :error .. :data {..}}`.

   Returns the result-map, or ::unavailable when the service ns is missing.
   The state atom is swapped to `state'` under a lock; nil `state'` (a service
   that returns only the result-map) leaves the state untouched."
  [state-atom fname args]
  (if-let [f (svc fname)]
    (locking state-atom
      (let [r (apply f @state-atom args)
            [state' res] (if (map? r) [nil r] [(first r) (second r)])]
        (when state' (reset! state-atom state'))
        (or res {:status "ok"})))
    ::unavailable))


;; =============================================================================
;; Service result -> HTTP
;; =============================================================================

(defn- error-result?
  "True when a service result-map reports failure."
  [res]
  (let [st (some-> (:status res) status-str str/lower-case)]
    (contains? #{"error" "failed" "denied" "forbidden" "unauthorized" "not_found"} st)))

(defn- error-kind
  "Classify a failed service result: :denied, :not-found or :other."
  [res]
  (let [code (some-> (:code res) status-str str/lower-case)
        msg (str (or (:error res) ""))]
    (cond
      (or (contains? #{"denied" "forbidden" "unauthorized"} code)
          (re-find #"(?i)denied|capability|forbidden|unauthori[sz]ed|token" msg))
      :denied

      (or (contains? #{"not_found" "not-found"} code)
          (re-find #"(?i)no such|not found|not_found|unknown session|unknown file" msg))
      :not-found

      (contains? #{"conflict"} code)
      :conflict

      :else :other)))

(defn- error-response
  "Map a failed service result onto the §2.5 error envelope + status."
  [res]
  (if (= res ::unavailable)
    (unavailable)
    (case (error-kind res)
      :denied (err-response 403 "denied" "capability denied")
      :not-found (let [m (str (or (:error res) ""))]
                   (err-response 404 "not_found"
                                 (cond
                                   (re-find #"(?i)session" m) "no such session"
                                   (str/blank? m) "not found"
                                   :else m)))
      :conflict (err-response 409 "conflict" (str (or (:error res) "conflict")))
      (err-response 400 "bad_request" (if (str/blank? (str (or (:error res) "")))
                                        "request failed"
                                        (str (:error res)))))))

(defn- res-data
  "The payload of a service result-map: its `:data` map when present, else the
   result map itself minus the envelope keys (:status :error :code)."
  [res]
  (cond
    (map? (:data res)) (:data res)
    (map? res) (dissoc res :status :error :code)
    :else {}))

(defn- ok-response
  "200 `{\"status\":\"ok\", ...data}` (or the mapped error response)."
  ([res] (ok-response res nil))
  ([res extra]
   (cond
     (= res ::unavailable) (unavailable)
     (error-result? res) (error-response res)
     :else (json-response 200 (merge {"status" "ok"}
                                     (if (map? (res-data res)) (res-data res) {})
                                     extra)))))


;; =============================================================================
;; Static files (resources/public/ or :public-dir)
;; =============================================================================

(def ^:private mime-types
  {"html" "text/html; charset=utf-8"
   "htm" "text/html; charset=utf-8"
   "css" "text/css; charset=utf-8"
   "js" "application/javascript; charset=utf-8"
   "mjs" "application/javascript; charset=utf-8"
   "json" "application/json; charset=utf-8"
   "map" "application/json; charset=utf-8"
   "svg" "image/svg+xml"
   "png" "image/png"
   "jpg" "image/jpeg"
   "jpeg" "image/jpeg"
   "gif" "image/gif"
   "webp" "image/webp"
   "ico" "image/x-icon"
   "woff" "font/woff"
   "woff2" "font/woff2"
   "ttf" "font/ttf"
   "otf" "font/otf"
   "txt" "text/plain; charset=utf-8"
   "wasm" "application/wasm"})

(defn- ext-of [path]
  (some-> (re-find #"\.([A-Za-z0-9]+)$" (str path)) second str/lower-case))

(defn- mime-type [path]
  (get mime-types (ext-of path) "application/octet-stream"))

(defn- no-store? [path]
  (contains? #{"js" "mjs" "css"} (ext-of path)))

(defn- safe-rel-path?
  "True when `p` — already percent-decoded, relative to the public root — is a
   safe resource path: relative, no `.`/`..`/empty segments, no backslashes,
   no control characters. This is what stops path traversal."
  [p]
  (boolean
   (and (string? p)
        (not (str/blank? p))
        (not (str/starts-with? p "/"))
        (not (re-find #"[\x00-\x1f\\]" p))
        (every? (fn [seg] (and (seq seg) (not= seg ".") (not= seg "..")))
                (str/split p #"/")))))

(defn- canonical-file-under
  "The canonical File for `rel` under `root`, or nil when it does not exist or
   its canonical path escapes `root`. Second line of defence behind
   `safe-rel-path?`."
  [^File root rel]
  (try
    (let [root (.getCanonicalFile root)
          f (.getCanonicalFile (io/file root rel))
          root-path (.getPath root)
          f-path (.getPath f)]
      (when (and (.isFile f)
                 (or (str/starts-with? f-path (str root-path File/separator))
                     (= f-path root-path)))
        f))
    (catch Exception _ nil)))

(defn- classpath-resource
  "URL of classpath resource `public/<rel>`, or nil. Directory URLs are
   rejected (the resource must be a file)."
  [rel]
  (when-let [url (io/resource (str "public/" rel))]
    (let [s (str url)]
      (when-not (or (str/ends-with? s "/")
                    (and (str/starts-with? s "file:")
                         (.isDirectory (io/file url))))
        url))))

(defn- bytes-of
  "Read a File or URL into a byte array."
  [src]
  (cond
    (instance? File src)
    (with-open [in (io/input-stream src) out (ByteArrayOutputStream.)]
      (io/copy in out)
      (.toByteArray out))

    (instance? java.net.URL src)
    (with-open [in (io/input-stream ^java.net.URL src) out (ByteArrayOutputStream.)]
      (io/copy in out)
      (.toByteArray out))

    :else nil))

(defn- static-lookup
  "Resolve `rel` to a File (when :public-dir is set) or classpath URL."
  [opts rel]
  (if-let [dir (:public-dir opts)]
    (canonical-file-under (io/file dir) rel)
    (classpath-resource rel)))

(defn- static-response
  "Serve one static asset. `/` and any directory-style path map to index.html."
  [req opts]
  (let [uri (:uri req)
        raw (cond
              (or (nil? uri) (= "/" uri) (= "" uri)) "index.html"
              (str/starts-with? uri "/") (subs uri 1)
              :else uri)
        decoded (pct-decode raw)
        rel (if (str/ends-with? decoded "/") (str decoded "index.html") decoded)]
    (if-not (safe-rel-path? rel)
      (not-found)
      (if-let [src (static-lookup opts rel)]
        {:status 200
         :headers (cond-> {"Content-Type" (mime-type rel)}
                    (no-store? rel) (assoc "Cache-Control" "no-store"))
         :body (bytes-of src)}
        (not-found)))))


;; =============================================================================
;; API ops — each calls one service op and shapes the §2.5 body
;; =============================================================================

(defn- op-health []
  (json-response 200 {"status" "ok"
                      "ok" true
                      "service" "dao-sandbox"
                      "time" (System/currentTimeMillis)}))

(defn- op-master
  "GET /api/master — whether the development master key is enabled on this
  process, and its public key. Never returns the private key."
  []
  (json-response 200 {"status" "ok"
                      "enabled" (master/enabled?)
                      "publicKey" (master/public-key-of (master/configured-key))
                      "note" "development master key: unlimited tenure unlock"}))

(defn- op-yinbox
  "GET /api/yinbox — the yin.box python3:core runtime identity (non-Docker)."
  []
  (json-response 200 {"status" "ok"
                      "runtime" (yinbox/runtime-identity)}))

(defn- op-yinbox-eval
  "POST /api/yinbox/eval — run source through python3:core (Yin.VM, no Docker,
  no session). An unsupported Python feature is an explicit error, never a
  silent CPython fallback."
  [req]
  (let [{:keys [body error]} (json-body req)
        code (:code body)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? code)) (err-response 400 "bad_request" "code is required")
      :else (let [r (yinbox/eval-source code)]
              (json-response 200 {"status" (:status r)
                                  "value" (:value r)
                                  "valueText" (when (some? (:value r)) (str (:value r)))
                                  "output" (:output r)
                                  "error" (:error r)
                                  "ms" (:ms r)})))))

(defn- op-contracts
  "GET /api/contracts — the resource-contract catalogue the IDE offers:
  the provider's live list when DAO_SANDBOX_PROVIDER answers, else the
  built-in one. Each contract carries its address and expiry."
  []
  (let [{:keys [source contracts address]} (contracts/catalogue)]
    (json-response 200 {"status" "ok"
                        "source" source
                        "address" address
                        "contracts" contracts})))

(defn- op-providers
  "GET /api/providers — the resource providers the IDE knows about, each with
  its node identity, live capacity and contracts. A provider node's own report
  passes through when DAO_SANDBOX_PROVIDER answers, else the built-in
  catalogue is described as the one local provider."
  []
  (let [{:keys [source providers]} (contracts/providers)]
    (json-response 200 {"status" "ok"
                        "source" source
                        "providers" providers})))

(defn- warm-session-from-vault
  "Best-effort: after a session is created, restore the files its vault holds
   (decrypted with the request's `X-Sandbox-Key`) into the in-memory sandbox so
   Run/eval can execute them. A path that does not decrypt (wrong key, tampered
   envelope) or a service failure is skipped silently; a session with no vault
   (or a request with no key) is a no-op."
  [state-atom sid token key]
  (when (and key (string? sid) (not (str/blank? sid)))
    (doseq [p (try (vault/list-paths sid) (catch Throwable _ []))]
      (let [src (try (vault/read-file sid p key) (catch Throwable _ nil))]
        (when (string? src)
          (try (service-call state-atom 'op-put-file [sid p src token])
               (catch Throwable _ nil)))))))

(defn- op-create [state-atom req]
  (let [{:keys [body error]} (json-body req)
        key (key-of req)]
    (if error
      (err-response 400 "bad_request" error)
      (let [picked (contracts/find-contract (:contract body))
            cl (fn [v lo hi] (-> v long (max lo) (min hi)))
            ;; The development master key: entering the matching private key
            ;; (body.master or body.masterKey) unlocks unlimited tenure for
            ;; the session (see dao.sandbox.master).
            entered (or (:master body) (:masterKey body))
            master? (master/unlocked? entered)
            terms (if picked (contracts/terms picked) {})
            opts0 (merge terms body {:contract (:contract body)})
            opts (cond-> opts0
                   (:cpuCores opts0) (update :cpuCores #(cl % 1 4))
                   (:storageMb opts0) (update :storageMb #(cl % 16 4096)))]
        (cond
          (and (not (str/blank? (str (:contract body)))) (not picked))
          (err-response 400 "bad_request" (str "unknown contract: " (:contract body)))

          (and picked (contracts/expired? picked) (not master?))
          (err-response 410 "expired" (str "contract expired: " (:id picked)))

          :else
          (let [res (service-call state-atom 'op-create
                                  [(assoc opts
                                          :contract (or (:contract picked) (:contract body))
                                          :contract-address (:address picked)
                                          :contract-expires-at (:expiresAt picked)
                                          :masterKey (when master? entered)
                                          :master (boolean master?)
                                          :runtime :yin)])]
            ;; Warm the new session from its sealed vault, when the request
            ;; carries a key. Only for a successful create.
            (when-not (error-result? res)
              (let [d (res-data res)
                    sid (:id d)
                    token (:token d)]
                (warm-session-from-vault state-atom sid token key)))
            (ok-response res)))))))

(defn- op-list [state-atom]
  (let [res (service-call state-atom 'op-list [])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            sessions (cond
                       (vector? d) d
                       (sequential? (:sessions d)) (:sessions d)
                       (vector? (:sessions d)) (:sessions d)
                       (map? d) (vec (vals d))
                       :else [])]
        (json-response 200 {"status" "ok"
                            "sessions" (vec (for [s sessions]
                                              (if (map? s)
                                                (select-keys s [:id :name :status :files])
                                                {"id" (str s)})))})))))

(defn- normalize-session [s]
  (let [s (if (map? s) s {})]
    (-> s
        (update :files #(vec (map str (or % []))))
        (update :functions #(vec (or % []))))))

(defn- op-get [state-atom sid token]
  (let [res (service-call state-atom 'op-get [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            have-session? (contains? d :session)
            session (normalize-session (if have-session?
                                         (:session d)
                                         (dissoc d :sources :functions)))
            sources (if (map? (:sources d)) (:sources d) {})
            functions (let [from-service (seq (:functions d))]
                        (if from-service
                          (vec from-service)
                          (vec (or (:functions session) []))))]
        (json-response 200 {"status" "ok"
                            "session" (assoc session :functions (vec functions))
                            "sources" sources})))))

(defn- op-close [state-atom sid token]
  (let [res (service-call state-atom 'op-close [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else (json-response 200 {"status" "ok" "closed" true}))))

(defn- valid-file-path? [p]
  (and (string? p) (safe-rel-path? p)))

(defn- op-put-file [state-atom sid fpath token req]
  (let [{:keys [body error]} (json-body req)
        key (key-of req)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (valid-file-path? fpath)) (err-response 400 "bad_request" "invalid path")
      (not (string? (:source body))) (err-response 400 "bad_request" "missing source")
      :else
      (let [res (service-call state-atom 'op-put-file [sid fpath (:source body) token])]
        (cond
          (= res ::unavailable) (unavailable)
          (error-result? res) (error-response res)
          :else (let [d (res-data res)
                      p (or (:path d) fpath)]
                  ;; The sandbox keeps the plaintext in RAM for Run/eval; the
                  ;; durable vault copy is sealed under the request's key. No
                  ;; key header -> no vault write (behavior unchanged).
                  (when key
                    (vault-safe vault/write-file! sid p (:source body) key))
                  (json-response 200 {"status" "ok"
                                      "path" p})))))))

(defn- op-delete-file [state-atom sid fpath token]
  (if-not (valid-file-path? fpath)
    (err-response 400 "bad_request" "invalid path")
    (let [res (service-call state-atom 'op-delete-file [sid fpath token])]
      (cond
        (= res ::unavailable) (unavailable)
        (error-result? res) (error-response res)
        :else (do (vault-safe vault/delete-file! sid fpath)
                  (json-response 200 {"status" "ok" "deleted" true "path" fpath}))))))

(defn- op-purge-files
  "POST /api/sessions/:id/purge — delete every host-side (vault) copy of this
  session's files. The user's browser holds the only key, so purging the
  ciphertext makes the files unrecoverable. Also clears the in-RAM sandbox
  files so the session is truly empty afterwards. Cap: :sandbox/write."
  [state-atom sid token]
  (let [res (service-call state-atom 'op-get [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [paths (try (vault/list-paths sid) (catch Throwable _ []))
            purged (try (vault/purge-session! sid) (catch Throwable _ false))]
        (doseq [p paths]
          (try (service-call state-atom 'op-delete-file [sid p token])
               (catch Throwable _ nil)))
        (json-response 200 {"status" "ok"
                            "purged" true
                            "files" (count paths)
                            "vaultGone" (boolean purged)})))))

(defn- op-rename-file [state-atom sid fpath token req]
  (let [{:keys [body error]} (json-body req)
        to (or (:to body) (:newPath body) (:path body))]
    (cond
      error (err-response 400 "bad_request" error)
      (not (valid-file-path? fpath)) (err-response 400 "bad_request" "invalid path")
      (not (valid-file-path? to)) (err-response 400 "bad_request" "invalid path")
      (not (string? to)) (err-response 400 "bad_request" "missing to")
      :else
      (let [res (service-call state-atom 'op-rename-file [sid fpath to token])]
        (cond
          (= res ::unavailable) (unavailable)
          (error-result? res) (error-response res)
          :else (let [d (res-data res)]
                  (json-response 200 {"status" "ok"
                                      "path" (or (:path d) to)})))))))

(defn- op-get-file
  "GET /api/sessions/:id/files/:path.

  When the request carries a valid `X-Sandbox-Key` the response is derived
  from the sealed vault entry: the file is decrypted with that key, and a
  key that does not decrypt the sealed copy gets an error (never another
  key's plaintext). Without a key header the legacy in-RAM plaintext is
  returned (backwards compatible)."
  [state-atom sid fpath token req]
  (if-not (valid-file-path? fpath)
    (err-response 400 "bad_request" "invalid path")
    (let [res (service-call state-atom 'op-get-file [sid fpath token])
          key (key-of req)]
      (cond
        (= res ::unavailable) (unavailable)
        (error-result? res) (error-response res)
        :else
        (let [d (res-data res)
              mem (cond
                    (string? (:source res)) (:source res)
                    (string? (:source d)) (:source d)
                    (string? d) d
                    :else nil)
              sealed (when key (try (vault/read-file sid fpath key) (catch Throwable _ nil)))]
          (if key
            ;; Keyed read: only the sealed copy decrypts for this key. If the
            ;; sealed entry exists but does not open (wrong key), refuse; if no
            ;; sealed entry exists at all, fall back to the in-RAM copy only
            ;; when the vault has no record of the path (legacy plaintext).
            (cond
              (some? sealed)
              (json-response 200 {"status" "ok"
                                  "path" (or (:path d) (:path res) fpath)
                                  "source" sealed})
              (contains? (set (try (vault/list-paths sid) (catch Throwable _ []))) fpath)
              (err-response 403 "denied" "wrong key: sealed file does not decrypt with this key")
              :else
              (json-response 200 {"status" "ok"
                                  "path" (or (:path d) (:path res) fpath)
                                  "source" mem}))
            (json-response 200 {"status" "ok"
                                "path" (or (:path d) (:path res) fpath)
                                "source" mem})))))))

(defn- eval-response
  "Eval/run shaping. 403/404 when the service refused auth or the session is
   gone; otherwise a 200 whose `status` is the evaluation's own outcome."
  [res]
  (cond
    (= res ::unavailable) (unavailable)
    (error-result? res) (case (error-kind res)
                          :denied (err-response 403 "denied" "capability denied")
                          :not-found (err-response 404 "not_found" "no such session")
                          ;; a failure the evaluation itself produced (e.g.
                          ;; compile error) is still a 200 eval result
                          (let [d (if (map? (:data res)) (:data res) res)
                                st (status-str (:status d))
                                ok? (or (nil? st) (= "ok" st) (= "success" st))
                                v (:value d)]
                            (json-response 200
                                           (cond-> {"status" (if ok? "ok" "error")
                                                    "value" v
                                                    "valueText" (or (:valueText d)
                                                                    (when (some? v)
                                                                      (if (string? v) v (pr-str v))))
                                                    "output" (vec (or (:output d) []))
                                                    "error" (:error d)
                                                    "frame" (:frame d)
                                                    "ms" (or (:ms d) 0)}
                                             (:runtime d) (assoc "runtime" (:runtime d))
                                             (:escalated d) (assoc "escalated" (:escalated d))))))
    :else
    (let [d (if (map? (:data res)) (:data res) res)
          st (status-str (:status d))
          ok? (or (nil? st) (= "ok" st) (= "success" st))
          v (:value d)]
      (json-response 200
                     (cond-> {"status" (if ok? "ok" "error")
                              "value" v
                              "valueText" (or (:valueText d)
                                              (when (some? v)
                                                (if (string? v) v (pr-str v))))
                              "output" (vec (or (:output d) []))
                              "error" (:error d)
                              "frame" (:frame d)
                              "ms" (or (:ms d) 0)}
                       (:runtime d) (assoc "runtime" (:runtime d))
                       (:escalated d) (assoc "escalated" (:escalated d)))))))

(defn- op-complete [state-atom sid token req]
  ;; Inference never holds the session registry lock or executes editor text.
  (let [{:keys [body error]} (json-body req)
        {:keys [prefix suffix]} body
        allowed? (svc 'may-complete?)]
    (cond
      (not (and allowed? (allowed? @state-atom sid token)))
      (err-response 403 "denied" "Open writable session required")
      (or error (not (string? prefix)) (not (string? suffix))
          (> (count prefix) 3000) (> (count suffix) 800))
      (err-response 400 "bad_request" "Invalid completion context")
      :else (try (let [cfg ((svc 'completion-config-for) @state-atom sid)]
                   (json-response {"completion" (completion/suggest-with prefix suffix (or cfg {}))}))
                 (catch Exception _ (err-response 503 "unavailable" "Completion provider unavailable"))))))

(defn- op-config-get [state-atom sid token]
  (let [res (service-call state-atom 'op-config-get [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else (json-response 200 {"status" "ok" "config" (or (:config (res-data res)) (:config res))}))))

(defn- op-config-set [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)
        {:keys [provider baseUrl apiKey model]} body]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? provider)) (err-response 400 "bad_request" "missing provider")
      :else (let [res (service-call state-atom 'op-config-set
                                    [sid token provider baseUrl apiKey model])]
              (cond
                (= res ::unavailable) (unavailable)
                (error-result? res) (error-response res)
                :else (json-response 200 {"status" "ok"
                                          "config" (or (:config (res-data res)) (:config res))}))))))

(defn- op-eval [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? (:code body))) (err-response 400 "bad_request" "missing code")
      (and (contains? body :path) (not (string? (:path body))))
      (err-response 400 "bad_request" "invalid path")
      :else (eval-response (service-call state-atom 'op-eval [sid (:code body) token (:path body)])))))

(defn- op-run [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? (:path body))) (err-response 400 "bad_request" "missing path")
      :else (eval-response (service-call state-atom 'op-run [sid (:path body) token])))))

(defn- op-snapshot [state-atom sid token]
  (let [res (service-call state-atom 'op-snapshot [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            hash (cond
                   (string? d) d
                   (string? (:data res)) (:data res)
                   :else (or (:hash d) (:snapshot/hash d) (:snapshot-hash d)))]
        (json-response 200 {"status" "ok"
                            "hash" hash
                            "size" (or (:size d) (:snapshot/size d) 0)})))))

(defn- normalize-snapshot [s]
  (if (map? s)
    {"hash" (or (:hash s) (:snapshot/hash s) (:snapshot-hash s))
     "at" (or (:at s) (:snapshot/at s) (:created-at s) (:createdAt s))
     "size" (or (:size s) (:snapshot/size s) 0)}
    {"hash" (str s) "at" nil "size" 0}))

(defn- op-snapshots [state-atom sid token]
  (let [res (service-call state-atom 'op-snapshots [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            list (cond
                   (vector? d) d
                   (sequential? (:snapshots d)) (:snapshots d)
                   (vector? (:snapshots d)) (:snapshots d)
                   :else [])]
        (json-response 200 {"status" "ok"
                            "snapshots" (mapv normalize-snapshot list)})))))

(defn- op-restore [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? (:hash body))) (err-response 400 "bad_request" "missing hash")
      :else
      (let [res (service-call state-atom 'op-restore [sid (:hash body) token])]
        (cond
          (= res ::unavailable) (unavailable)
          (error-result? res) (error-response res)
          :else
          (let [d (res-data res)]
            (json-response 200 {"status" "ok"
                                "restored" true
                                "hash" (or (:hash d) (:snapshot/hash d) (:hash body))})))))))

(defn- op-functions [state-atom sid token]
  (let [res (service-call state-atom 'op-functions [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            fns (cond
                  (vector? d) d
                  (sequential? (:functions d)) (:functions d)
                  (vector? (:functions d)) (:functions d)
                  :else [])]
        (json-response 200 {"status" "ok" "functions" (vec fns)})))))

(defn- cap-keyword
  "REST cap string (\"sandbox/read\") or keyword -> capability keyword."
  [c]
  (cond
    (keyword? c) c
    (string? c) (let [s (str/trim c)
                      [a b] (str/split s #"/" 2)]
                  (if b (keyword a b) (keyword s)))
    :else nil))

(defn- cap-string
  "Capability keyword -> its §2.5 string form (`:sandbox/read` -> \"sandbox/read\")."
  [c]
  (cond
    (keyword? c) (if-let [ns (namespace c)] (str ns "/" (name c)) (name c))
    (string? c) c
    :else (str c)))

(defn- normalize-caps
  "Caps as §2.5 strings. A bare name (\"read\") that lost its namespace from the
   service is mapped back onto the matching requested cap, or the sandbox/
   namespace when it names a known capability."
  [returned requested]
  (let [known #{"sandbox/read" "sandbox/eval" "sandbox/write"
                "sandbox/snapshot" "sandbox/lease"}
        req-strings (set (map cap-string requested))]
    (mapv (fn [c]
            (let [s (cap-string c)]
              (cond
                (str/includes? s "/") s
                (some #(str/ends-with? % (str "/" s)) req-strings)
                (first (filter #(str/ends-with? % (str "/" s)) req-strings))
                (contains? known (str "sandbox/" s)) (str "sandbox/" s)
                :else s)))
          returned)))

(defn- op-share [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (sequential? (:caps body))) (err-response 400 "bad_request" "missing caps")
      :else
      (let [caps (vec (keep cap-keyword (:caps body)))
            ttl (or (:ttlSeconds body) (:ttl-seconds body))
            req-map (cond-> {:caps caps}
                      (some? ttl) (assoc :ttl-seconds ttl))
            res (service-call state-atom 'op-share [sid req-map token])]
        (cond
          (= res ::unavailable) (unavailable)
          (error-result? res) (error-response res)
          :else
          (let [d (res-data res)]
            (json-response 200 {"status" "ok"
                                "token" (or (:token d) (:data res))
                                "caps" (normalize-caps (or (:caps d) caps) caps)})))))))

(defn- normalize-lease [l]
  (let [l (if (map? l) l {})]
    {"state" (or (status-str (:state l)) (status-str (:lease/state l)))
     "remainingMs" (or (:remainingMs l) (:remaining-ms l) (:lease/remainingMs l) 0)
     "windowMs" (or (:windowMs l) (:window-ms l) 0)
     "unlimited" (boolean (:unlimited l))}))

(defn- op-renew [state-atom sid token]
  (let [res (service-call state-atom 'op-renew [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            lease (cond
                    (map? (:lease d)) (:lease d)
                    (map? (:lease res)) (:lease res)
                    :else d)]
        (json-response 200 {"status" "ok" "lease" (normalize-lease lease)})))))

(defn- op-lease [state-atom sid token]
  (let [res (service-call state-atom 'op-lease [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            lease (if (map? (:lease d)) (:lease d) (if (map? (:lease res)) (:lease res) d))
            l (normalize-lease lease)]
        (json-response 200 {"status" "ok"
                            "state" (get l "state")
                            "remainingMs" (get l "remainingMs")
                            "windowMs" (get l "windowMs")
                            "unlimited" (get l "unlimited")})))))

(defn- op-output [state-atom sid token]
  (let [res (service-call state-atom 'op-output [sid token])]
    (cond
      (= res ::unavailable) (unavailable)
      (error-result? res) (error-response res)
      :else
      (let [d (res-data res)
            out (cond
                  (vector? d) d
                  (sequential? (:output d)) (:output d)
                  (vector? (:output d)) (:output d)
                  :else [])]
        (json-response 200 {"status" "ok" "output" (vec out)})))))


;; -----------------------------------------------------------------------------
;; Terminal (§2D): host-side allowlist + the session's Docker container.
;; The bearer string is forwarded to the service untouched; the service
;; enforces :sandbox/eval. A terminal failure is reported in-band (see
;; terminal-response) so the client can read `cwd` after a refused command.
;; -----------------------------------------------------------------------------

(defn- term-cwd-of
  "The session's current terminal cwd, for the `cwd` field on a terminal error."
  [state-atom sid]
  (try
    (let [s (get-in @state-atom [:sessions sid])]
      (not-empty (some-> (:term-cwd s) str)))
    (catch Throwable _ nil)))

(defn- term-denied? [res]
  (let [code (some-> (:code res) status-str str/lower-case)
        msg (str (or (:error res) ""))]
    (or (contains? #{"denied" "forbidden" "unauthorized"} code)
        (re-find #"(?i)capability denied|unauthori[sz]ed" msg))))

(defn- terminal-response
  "A terminal op's HTTP answer. Auth/session failures keep the §2.5 envelope
  (403/404/503). Anything else is an in-band 200 `status: error` carrying the
  command's exitCode and the unchanged cwd, next to the §2D ok body."
  [res state-atom sid]
  (cond
    (= res ::unavailable) (unavailable)

    (or (contains? #{"denied" "forbidden" "unauthorized"} (some-> (:code res) status-str str/lower-case))
        (term-denied? res))
    (error-response res)

    (contains? #{"not_found" "not-found"} (some-> (:code res) status-str str/lower-case))
    (error-response res)

    (error-result? res)
    (let [d (if (map? (:data res)) (:data res) {})
          cwd (or (:cwd d) (term-cwd-of state-atom sid) "/work")]
      (json-response 200 {"status" "error"
                          "error" (or (:error res) "terminal command failed")
                          "code" (or (:code res) "terminal_error")
                          "exitCode" (long (or (:exitCode d) 126))
                          "cwd" cwd
                          "stdout" (or (:stdout d) "")
                          "stderr" (or (:stderr d) "")
                          "timedOut" (boolean (:timedOut d))}))

    :else
    (let [d (res-data res)]
      (json-response 200 {"status" "ok"
                          "stdout" (or (:stdout d) "")
                          "stderr" (or (:stderr d) "")
                          "exitCode" (long (or (:exitCode d) 0))
                          "cwd" (or (:cwd d) (term-cwd-of state-atom sid) "/work")
                          "timedOut" (boolean (:timedOut d))
                          "ms" (long (or (:ms d) 0))}))))

(defn- term-op-terminal
  "POST /api/sessions/:id/terminal — shape the §2D table."
  [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)
        command (:command body)
        cwd (:cwd body)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (string? command)) (err-response 400 "bad_request" "command is required")
      (str/blank? command) (err-response 400 "bad_request" "command is required")
      (and (some? cwd) (not (string? cwd)))
      (err-response 400 "bad_request" "cwd must be a string")
      :else
      (let [res (service-call state-atom 'op-terminal
                              [sid command (when (string? cwd) cwd) token])]
        (cond
          (= res ::unavailable) (unavailable)
          (map? res) (terminal-response res state-atom sid)
          :else (ok-response res))))))

(defn- term-op-install
  "POST /api/sessions/:id/install — shape the §2D table."
  [state-atom sid token req]
  (let [{:keys [body error]} (json-body req)
        packages (:packages body)]
    (cond
      error (err-response 400 "bad_request" error)
      (not (sequential? packages)) (err-response 400 "bad_request" "packages is required")
      (str/blank? (str/join "" (map #(if (nil? %) "" (str %)) packages)))
      (err-response 400 "bad_request" "packages is required")
      :else
      (let [pkgs (vec (map (fn [p] (if (string? p) p (str p))) packages))
            res (service-call state-atom 'op-install-packages [sid pkgs token])]
        (cond
          (= res ::unavailable) (unavailable)
          (error-result? res) (error-response res)
          :else (ok-response res))))))

(defn- op-terminal
  "The §2D terminal handler (exposed for tests)."
  [state-atom sid token req]
  (term-op-terminal state-atom sid token req))

(defn- op-install-packages
  "The §2D install handler (exposed for tests)."
  [state-atom sid token req]
  (term-op-install state-atom sid token req))


;; =============================================================================
;; Routing
;; =============================================================================

(defn- api-route
  "Route an `/api/...` request (segments already decoded, `api` stripped)."
  [req state-atom parts]
  (let [method (:request-method req)
        sid (second parts)
        token (token-of req)]
    (cond
      (= parts ["health"])
      (if (= method :get) (op-health) (method-not-allowed))

      (= parts ["yinbox"])
      (if (= method :get) (op-yinbox) (method-not-allowed))

      (= parts ["yinbox" "eval"])
      (if (= method :post) (op-yinbox-eval req) (method-not-allowed))

      (= parts ["contracts"])
      (if (= method :get) (op-contracts) (method-not-allowed))

      (= parts ["providers"])
      (if (= method :get) (op-providers) (method-not-allowed))

      (= parts ["master"])
      (if (= method :get) (op-master) (method-not-allowed))

      (= parts ["sessions"])
      (cond
        (= method :get) (op-list state-atom)
        (= method :post) (op-create state-atom req)
        :else (method-not-allowed))

      (and (= "sessions" (first parts))
           (>= (count parts) 2)
           (= sid ""))
      (not-found)

      (and (= "sessions" (first parts)) (>= (count parts) 4)
           (= "files" (nth parts 2))
           (= "rename" (last parts))
           (= method :post))
      (let [fpath (str/join "/" (subvec parts 3 (dec (count parts))))]
        (if (str/blank? fpath)
          (err-response 400 "bad_request" "invalid path")
          (op-rename-file state-atom sid fpath token req)))

      (and (= "sessions" (first parts)) (>= (count parts) 3)
           (= "files" (nth parts 2)))
      (let [fpath (str/join "/" (subvec parts 3))]
        (cond
          (= method :get) (if (str/blank? fpath)
                            (not-found)
                            (op-get-file state-atom sid fpath token req))
          (= method :put) (op-put-file state-atom sid fpath token req)
          (= method :delete) (if (str/blank? fpath)
                               (not-found)
                               (op-delete-file state-atom sid fpath token))
          :else (method-not-allowed)))

      (and (= "sessions" (first parts)) (= 2 (count parts)))
      (cond
        (= method :get) (op-get state-atom sid token)
        (= method :delete) (op-close state-atom sid token)
        :else (method-not-allowed))

      (and (= "sessions" (first parts)) (= 3 (count parts)))
      (let [action (nth parts 2)]
        (cond
          (= action "complete")
          (if (= method :post) (op-complete state-atom sid token req) (method-not-allowed))

          (= action "config")
          (cond
            (= method :get) (op-config-get state-atom sid token)
            (= method :post) (op-config-set state-atom sid token req)
            :else (method-not-allowed))

          (= action "eval")
          (if (= method :post) (op-eval state-atom sid token req) (method-not-allowed))

          (= action "run")
          (if (= method :post) (op-run state-atom sid token req) (method-not-allowed))

          (= action "snapshot")
          (if (= method :post) (op-snapshot state-atom sid token) (method-not-allowed))

          (= action "snapshots")
          (if (= method :get) (op-snapshots state-atom sid token) (method-not-allowed))

          (= action "restore")
          (if (= method :post) (op-restore state-atom sid token req) (method-not-allowed))

          (= action "functions")
          (if (= method :get) (op-functions state-atom sid token) (method-not-allowed))

          (= action "share")
          (if (= method :post) (op-share state-atom sid token req) (method-not-allowed))

          (= action "renew")
          (if (= method :post) (op-renew state-atom sid token) (method-not-allowed))

          (= action "lease")
          (if (= method :get) (op-lease state-atom sid token) (method-not-allowed))

          (= action "output")
          (if (= method :get) (op-output state-atom sid token) (method-not-allowed))

          (= action "purge")
          (if (= method :post) (op-purge-files state-atom sid token) (method-not-allowed))

          (= action "terminal")
          (if (= method :post) (term-op-terminal state-atom sid token req) (method-not-allowed))

          (= action "install")
          (if (= method :post) (term-op-install state-atom sid token req) (method-not-allowed))

          :else (not-found)))

      :else (not-found))))

(defn- handle
  "Ring handler: static for everything outside /api, JSON REST under /api."
  [state-atom opts req]
  (let [uri (or (:uri req) "/")
        method (:request-method req)]
    (if (or (= uri "/api") (str/starts-with? uri "/api/"))
      (let [parts (->> (str/split uri #"/")
                       (remove str/blank?)
                       (mapv pct-decode)
                       (vec))]
        (if (= "api" (first parts))
          (api-route req state-atom (subvec parts 1))
          (not-found)))
      (if (or (= method :get) (= method :head))
        (let [resp (static-response req opts)]
          (if (= method :head) (assoc resp :body nil) resp))
        (method-not-allowed)))))

(defn- make-handler [state-atom opts]
  (fn [req]
    (try
      (handle state-atom opts req)
      (catch Throwable t
        (binding [*out* *err*]
          (println "[dao.sandbox.web] unhandled" (.getName (class t)) (str (.getMessage t)))
          (.printStackTrace t))
        (err-response 500 "internal" "internal error")))))


;; =============================================================================
;; Lifecycle
;; =============================================================================

(defn start!
  "Start the HTTP server. Returns

     {:port <actual port> :state <atom> :server <http-kit HttpServer>
      :stop-fn <fn>      :sweeper <stop-fn|nil>}

   Options:
     :port         listen port (default 8080; 0 picks an ephemeral port)
     :ip           bind address (default loopback)
     :state        existing state atom (or initial state map) to share with the
                   service; default (service/initial-state)
     :sweeper-ms   lease sweeper interval in ms (default 1000; nil/0 disables)
     :public-dir   serve static files from this directory instead of classpath
                   `public/` (tests / dev only)"
  ([] (start! {}))
  ([{:keys [port ip state sweeper-ms public-dir]
     :or {port default-port ip default-ip sweeper-ms default-sweeper-ms}}]
   (let [state-atom (cond
                      (instance? clojure.lang.IAtom state) state
                      (map? state) (atom state)
                      :else (atom (initial-state)))
         sweeper (when (and sweeper-ms (pos? (long sweeper-ms)))
                   (start-sweeper state-atom (long sweeper-ms)))
         opts {:public-dir public-dir}
         handler (make-handler state-atom opts)
         server (http/run-server handler
                                 {:ip ip
                                  :port (int port)
                                  :max-body (* 4 1024 1024)
                                  :legacy-return-value? false})
         actual-port (http/server-port server)
         stopped? (atom false)
         stop-fn (fn []
                   (if (compare-and-set! stopped? false true)
                     (do
                       (when sweeper
                         (try (sweeper) (catch Throwable _ nil)))
                       (try
                         (let [p (http/server-stop! server {:timeout 200})]
                           (when (instance? clojure.lang.IDeref p)
                             (deref p 2000 nil)))
                         (catch Throwable _ nil))
                       (when-let [shutdown (svc 'shutdown!)] (shutdown state-atom))
                       :stopped)
                     :stopped))]
     {:port actual-port
      :state state-atom
      :server server
      :stop-fn stop-fn
      :sweeper sweeper})))

(defn stop!
  "Stop the server started by `start!`: stop the lease sweeper, then close the
   http-kit listener. Idempotent. Returns :stopped."
  [server]
  (let [m (if (map? server) server {})]
    (cond
      (:stop-fn m) (do ((:stop-fn m)) :stopped)
      (:server m) (do (try (http/server-stop! (:server m) {:timeout 200})
                           (catch Throwable _ nil))
                      :stopped)
      :else :stopped)))

(defn -main
  "CLI entry: `clojure -M:web [port]` (default 8080). Starts the server, prints
   the local URL, then blocks until the JVM is killed."
  [& args]
  (let [port (or (try (some-> (first args) str/trim Integer/parseInt)
                      (catch Exception _ nil))
                 default-port)
        {:keys [port] :as srv} (start! {:port port})]
    (println "dao.sandbox web IDE listening")
    (println (str "  local: http://127.0.0.1:" port))
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (stop! srv))))
    (println (str "  api:   http://127.0.0.1:" port "/api/health"))
    (println (if (service-available?)
               "  service: dao.sandbox.service loaded"
               "  service: NOT AVAILABLE (static + /api/health only)"))
    (flush)
    @(promise)))