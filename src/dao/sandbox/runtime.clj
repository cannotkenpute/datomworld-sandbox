(ns dao.sandbox.runtime
  "Module 12 — the sandbox itself (contract §3.12).

  A sandbox is a plain map that bundles the prototype's pieces: an append-only
  fact log (dao.sandbox.facts), a DaoJing content store (jing), a DaoSpace tuple
  space (space), an event stream (events), a lease book (lease), the running Yin
  engine (engine), plus the files/defs that make up its Python program. Every
  operation returns a new sandbox map; nothing mutates in place and there is no
  hidden state outside the map + the append-only fact log.

  Non-goals (honest): no OS isolation (every sandbox is in-process in one JVM;
  the isolation boundary is a seam, not a feature), no full Python (Yang subset
  only), no persistence, no billing, no accounts. `judge` is run on the lease on
  demand (no background reaper).

  Sibling namespaces are resolved lazily with `requiring-resolve` so this
  namespace compiles even while other modules are still being written; a
  missing module fails at call time, not at load time."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; lazy module access

(defn- call
  "Resolve and invoke dao.sandbox.<mod>/<fname> at call time."
  [mod fname & args]
  (apply (requiring-resolve (symbol (str "dao.sandbox." mod) (name fname))) args))

(defn- now-ms [] (System/currentTimeMillis))

;; ---------------------------------------------------------------------------
;; small pure helpers

(defn- def-lines
  "The Python `def` source lines of `src`, trimmed, in file order.
  The Yang subset only has single-line defs, so one line == one def source."
  [src]
  (->> (str/split-lines (str src))
       (map str/trim)
       (filter #(str/starts-with? % "def "))))

(defn- file-defs
  "All def sources in `files` (path -> source), following `order`."
  [files order]
  (vec (mapcat (fn [p] (def-lines (get files p ""))) order)))

(defn- add-facts [facts triples]
  (call "facts" "tx" facts triples))

(defn- eval-engine
  "Run defs + expr on an engine via engine/eval-program (program-ast inside)."
  [engine defs expr]
  (call "engine" "eval-program" engine (vec defs) (str expr)))

(defn- append-event!
  "Best-effort append to the sandbox event stream. A full/closed stream must
  never break an evaluation, so transport failure is ignored (events are an
  observation channel here, not the source of truth — the facts are)."
  [sandbox event]
  (when-let [h (:sandbox/events sandbox)]
    (try
      (call "events" "append!" h event)
      (catch Throwable _ nil))))

;; ---------------------------------------------------------------------------
;; lease helpers

(defn- judged-lease
  "Judge the sandbox lease book at `now`. Returns {:book :state :cause}."
  [sandbox now]
  (let [{:keys [book reclaimed]} (call "lease" "judge" (:sandbox/lease-book sandbox) now)
        id (:sandbox/lease sandbox)
        hit (first (filter #(= id (:lease/id %)) reclaimed))]
    {:book book
     :state (if hit "reclaimed" (call "lease" "state" book id))
     :cause (:lease/cause hit)}))

(defn- reclaimed-cause
  "Cause keyword when the sandbox lease is dead at `now` (judged now), else nil.
  Pure: the verdict is a function of (book, now); nothing is remembered."
  [sandbox now]
  (let [{:keys [state cause]} (judged-lease sandbox now)]
    (when (= "reclaimed" state) (or cause :silence))))

(defn- mark-reclaimed
  "If the lease is dead at `now`, flip an open sandbox to :reclaimed and append the
  status + lease-state facts. Returns sandbox' with the judged book."
  [sandbox now]
  (let [{:keys [book]} (judged-lease sandbox now)
        cause (reclaimed-cause sandbox now)]
    (if (and cause (= :open (:sandbox/status sandbox)))
      (let [facts0 (:sandbox/facts sandbox)
            facts1 (add-facts facts0
                              [[(:sandbox/eid sandbox) :sbx/status "reclaimed"]
                               [(:sandbox/lease-eid sandbox) :lease/state "reclaimed"]])
            sandbox' (assoc sandbox
                            :sandbox/status :reclaimed
                            :sandbox/lease-book book
                            :sandbox/facts facts1
                            :sandbox/now now)]
        (append-event! sandbox' {:event/type :lease/reclaimed
                                 :lease/id (:sandbox/lease sandbox)
                                 :lease/cause cause})
        sandbox')
      (assoc sandbox :sandbox/lease-book book :sandbox/now now))))

;; ---------------------------------------------------------------------------
;; create

(defn create
  "Create a sandbox. opts: {:name \"alpha\" :owner \"me\" :dir \"…\" :now ms}
  (defaults: name \"sandbox\", owner \"me\", dir a fresh temp dir, now the wall
  clock; optional :lease-duration-ms / :lease-max-tenure-ms). A `:lease-duration-ms`
  or `:lease-max-tenure-ms` of `:none` means unlimited (no silence / no cap).
  Returns the sandbox map with :sandbox/eid (numeric entity id) and
  :sandbox/status :open."
  [{:keys [name owner dir now lease-duration-ms lease-max-tenure-ms]
    :or {name "sandbox" owner "me"
         lease-duration-ms 60000 lease-max-tenure-ms 3600000}}]
  (let [now (or now (now-ms))
        ;; `:none` is the explicit unlimited marker (nil would be defaulted by
        ;; the :or above); the lease layer treats a nil duration/cap as "never".
        dur (if (= :none lease-duration-ms) nil lease-duration-ms)
        cap (if (= :none lease-max-tenure-ms) nil lease-max-tenure-ms)
        dir (or dir (str (System/getProperty "java.io.tmpdir")
                         "/dao-sandbox-" name "-" now))
        facts0 []
        eid (call "facts" "next-eid" facts0)
        facts1 (add-facts facts0
                          [[eid :sbx/kind "sandbox"]
                           [eid :sbx/key name]
                           [eid :sbx/owner owner]
                           [eid :sbx/status "open"]
                           [eid :sbx/created-at now]])
        ;; deterministic, plain-data id scoped to this sandbox's own book
        lease-id (str "lease-" name "-" eid)
        book0 (call "lease" "grant" {:leases {}}
                    {:lease/id lease-id
                     :lease/holder owner
                     :lease/duration-ms dur
                     :lease/max-tenure-ms cap}
                    now)
        lease-eid (call "facts" "next-eid" facts1)
        facts2 (add-facts facts1 [[lease-eid :sbx/kind "lease"]
                                  [lease-eid :lease/id lease-id]
                                  [lease-eid :lease/holder owner]
                                  [lease-eid :lease/state "granted"]])
        jing (call "jing" "create" dir)]
    {:sandbox/name name
     :sandbox/owner owner
     :sandbox/eid eid
     :sandbox/status :open
     :sandbox/created-at now
     :sandbox/now now
     :sandbox/dir (:dir jing)
     :sandbox/files {}
     :sandbox/file-order []
     :sandbox/defs []
     :sandbox/engine (call "engine" "create")
     :sandbox/jing jing
     :sandbox/space (call "space" "create")
     :sandbox/events (call "events" "create!" {:capacity nil
                                              :identity (str "sbx:" name ":" eid)})
     :sandbox/lease lease-id
     :sandbox/lease-eid lease-eid
     :sandbox/lease-holder owner
     :sandbox/lease-duration-ms dur
     :sandbox/lease-max-tenure-ms cap
     :sandbox/lease-book book0
     :sandbox/facts facts2
     :sandbox/last nil}))

;; ---------------------------------------------------------------------------
;; files

(defn- existing-file-eid
  "Entity id already used for this path's file entity, if any. Appending to the
  same entity keeps the log append-only while `lookup` sees the latest source."
  [facts path]
  (or (some (fn [{:keys [e v]}] (when (= path v) e))
            (call "facts" "by-attr" facts :file/path))
      (call "facts" "next-eid" facts)))

(defn- file-ast-info
  "Compiled program (defs + None) for a file: {:ast-datoms … :ast-hash …}, or
  nil when the file has no defs or does not compile in the Yang subset."
  [source]
  (let [ds (def-lines source)]
    (when (seq ds)
      (try
        (let [ast (call "code" "program-ast" ds "None")]
          {:ast-datoms (call "code" "ast-datoms" ast)
           :ast-hash (call "code" "ast-hash" ast)})
        (catch Throwable _ nil)))))

(defn put-file
  "Add or replace a Python file in the sandbox. Returns sandbox'. Records the
  file as :file/* facts (best-effort compiled AST datoms + hash) and recomputes
  :sandbox/defs from every file's `def` lines in insertion order."
  [sandbox path source]
  (let [path (str path)
        source (str source)
        files (assoc (:sandbox/files sandbox) path source)
        order (if (some #{path} (:sandbox/file-order sandbox))
                (vec (:sandbox/file-order sandbox))
                (conj (vec (:sandbox/file-order sandbox)) path))
        defs (file-defs files order)
        facts0 (:sandbox/facts sandbox)
        eid (existing-file-eid facts0 path)
        ast-info (file-ast-info source)
        triples (concat [[eid :sbx/kind "file"]
                         [eid :file/path path]
                         [eid :file/source source]]
                        (when-let [d (:ast-datoms ast-info)]
                          [[eid :file/ast-datoms d]])
                        (when-let [h (:ast-hash ast-info)]
                          [[eid :file/ast-hash h]]))
        facts1 (add-facts facts0 triples)
        sandbox' (assoc sandbox
                        :sandbox/files files
                        :sandbox/file-order order
                        :sandbox/defs defs
                        :sandbox/facts facts1)]
    (append-event! sandbox' {:event/type :file :file/path path})
    sandbox'))

(defn delete-file
  "Remove a file from the sandbox. Returns sandbox' (unchanged if the path is
  absent). Records a :file/deleted fact and recomputes :sandbox/defs."
  [sandbox path]
  (let [path (str path)]
    (if-not (contains? (:sandbox/files sandbox) path)
      sandbox
      (let [files (dissoc (:sandbox/files sandbox) path)
            order (vec (remove #{path} (:sandbox/file-order sandbox)))
            defs (file-defs files order)
            facts0 (:sandbox/facts sandbox)
            eid (existing-file-eid facts0 path)
            facts1 (add-facts facts0 [[eid :file/deleted true] [eid :file/path path]])
            sandbox' (assoc sandbox
                            :sandbox/files files
                            :sandbox/file-order order
                            :sandbox/defs defs
                            :sandbox/facts facts1)]
        (append-event! sandbox' {:event/type :file/deleted :file/path path})
        sandbox'))))

(defn rename-file
  "Rename the file at `path` to `new-path`. Returns sandbox' (unchanged when the
  source path is absent or the paths are equal). Files, order, defs and the
  file's :file/path facts are updated."
  [sandbox path new-path]
  (let [path (str path) new-path (str new-path)]
    (if (or (not (contains? (:sandbox/files sandbox) path)) (= path new-path))
      sandbox
      (let [src (get (:sandbox/files sandbox) path)
            files (-> (:sandbox/files sandbox) (dissoc path) (assoc new-path src))
            order (mapv #(if (= % path) new-path %) (:sandbox/file-order sandbox))
            defs (file-defs files order)
            facts0 (:sandbox/facts sandbox)
            eid (existing-file-eid facts0 path)
            facts1 (add-facts facts0 [[eid :file/path new-path]])
            sandbox' (assoc sandbox
                            :sandbox/files files
                            :sandbox/file-order order
                            :sandbox/defs defs
                            :sandbox/facts facts1)]
        (append-event! sandbox' {:event/type :file/renamed
                                 :file/path path :file/new-path new-path})
        sandbox'))))

;; ---------------------------------------------------------------------------
;; eval-expr

(defn- record-denied-eval
  "Append an error :eval/* fact for a refused evaluation (capability or lease)."
  [sandbox expr error]
  (let [facts0 (:sandbox/facts sandbox)
        eid (call "facts" "next-eid" facts0)
        facts1 (add-facts facts0 [[eid :sbx/kind "eval"]
                                  [eid :eval/source (str expr)]
                                  [eid :eval/status "error"]
                                  [eid :eval/error error]])
        sandbox' (assoc sandbox :sandbox/facts facts1)]
    (append-event! sandbox' {:event/type :eval :eval/source (str expr)
                             :eval/status "error" :eval/error error})
    [sandbox' {:status :error :value nil :error error :output []}]))

(defn- run-eval
  "Evaluate defs + expr on the engine, record :eval/* and :out/text facts, and
  return [sandbox' result]."
  [sandbox expr now]
  (let [defs (vec (:sandbox/defs sandbox))
        engine0 (:sandbox/engine sandbox)
        out0 (vec (call "engine" "output" engine0))
        engine1 (eval-engine engine0 defs expr)
        out1 (vec (call "engine" "output" engine1))
        new-out (if (>= (count out1) (count out0))
                  (vec (subvec out1 (count out0)))
                  out1)
        status (call "engine" "status" engine1)
        value (call "engine" "value" engine1)
        err (call "engine" "error-message" engine1)
        ok? (= :ok status)
        error (when-not ok? (or err "eval error"))
        facts0 (:sandbox/facts sandbox)
        eid (call "facts" "next-eid" facts0)
        triples (concat [[eid :sbx/kind "eval"]
                         [eid :eval/source (str expr)]
                         [eid :eval/status (if ok? "ok" "error")]]
                        (when ok? [[eid :eval/value value]])
                        (when-not ok? [[eid :eval/error error]])
                        (map (fn [line] [eid :out/text (str line)]) new-out))
        facts1 (add-facts facts0 triples)
        result {:status (if ok? :ok :error)
                :value (when ok? value)
                :error error
                :output new-out}
        sandbox' (assoc sandbox
                        :sandbox/engine engine1
                        :sandbox/facts facts1
                        :sandbox/now now
                        :sandbox/last {:expr (str expr) :value (when ok? value)})]
    (append-event! sandbox' {:event/type :eval
                             :eval/source (str expr)
                             :eval/status (name (:status result))
                             :eval/value (:value result)
                             :out/text new-out})
    [sandbox' result]))

(defn eval-expr
  "Evaluate Python expression `expr` with the sandbox's file defs compiled in.

  Returns [sandbox' result] where result is
    {:status :ok|:error :value v :error s :output [line …]}.

  With a third opts map the evaluation is gated: {:token t} requires the Shibi
  token to carry :sandbox/eval (a missing token means no check); {:now ms}
  overrides the sandbox's logical clock for this call.

  Before running, the lease is judged at the sandbox's logical clock; a dead
  lease marks the sandbox :reclaimed and the eval is refused. A successful eval
  appends :eval/source/:eval/status/:eval/value (or :eval/error) facts plus one
  :out/text fact per captured stdout line, and emits an event on the stream."
  ([sandbox expr] (eval-expr sandbox expr nil))
  ([sandbox expr {:keys [token now] :as opts}]
   (let [now (or now (:sandbox/now sandbox) (now-ms))
         sandbox (mark-reclaimed sandbox now)
         denied (when token
                  (not (call "shibi" "allows?" token :sandbox/eval now)))]
     (cond
       (not= :open (:sandbox/status sandbox))
       (record-denied-eval sandbox expr (str "sandbox is " (name (:sandbox/status sandbox))))

       denied
       (record-denied-eval sandbox expr "capability denied: token lacks :sandbox/eval")

       :else
       (run-eval sandbox expr now)))))

;; ---------------------------------------------------------------------------
;; snapshot / restore

(defn snapshot!
  "Snapshot the sandbox's replay manifest (defs + last expr/value) into its
  DaoJing store. Returns [sandbox' {:snapshot/hash h}]. Also appends a
  :snapshot/* fact carrying the manifest hash and the file sources needed to
  replay it."
  [sandbox]
  (let [now (:sandbox/now sandbox)
        last-eval (:sandbox/last sandbox)
        program (mapv #(get (:sandbox/files sandbox) % "") (:sandbox/file-order sandbox))
        res (call "snapshot" "snapshot!"
                  (:sandbox/jing sandbox)
                  {:defs (:sandbox/defs sandbox)
                   :expr (or (:expr last-eval) "")
                   :value (:value last-eval)
                   :created-at now})
        h (:snapshot/hash res)
        facts0 (:sandbox/facts sandbox)
        eid (call "facts" "next-eid" facts0)
        facts1 (add-facts facts0 [[eid :sbx/kind "snapshot"]
                                  [eid :snapshot/hash h]
                                  [eid :snapshot/program program]])
        sandbox' (assoc sandbox
                        :sandbox/facts facts1
                        :sandbox/last-snapshot h)]
    (append-event! sandbox' {:event/type :snapshot :snapshot/hash h})
    [sandbox' {:snapshot/hash h :snapshot/size (:snapshot/size res)}]))

(defn restore
  "Restore snapshot `hash` into `sandbox` (typically a freshly created sandbox
  pointing at the same :dir / jing store). Replays the stored manifest through
  the engine so the restored sandbox carries the same defs and last value.
  Returns [sandbox' {:snapshot/hash h}]. Throws ex-info when the snapshot is
  missing or fails verification."
  [sandbox hash]
  (let [m (call "snapshot" "restore" (:sandbox/jing sandbox) hash)]
    (when (nil? m)
      (throw (ex-info "snapshot not found or failed verification"
                      {:snapshot/hash hash})))
    (let [program (vec (or (seq (:snapshot/program m)) (:defs m) []))
          sources (mapv str program)
          paths (mapv #(str "restored-" (inc %) ".py") (range (count sources)))
          files (zipmap paths sources)
          defs (let [d (file-defs files paths)]
                 (if (seq d) d (vec (:defs m))))
          expr (:expr m)
          replay? (and (string? expr) (not (str/blank? expr)))
          engine0 (call "engine" "create")
          engine1 (if replay? (eval-engine engine0 defs expr) engine0)
          now (:sandbox/now sandbox)
          facts0 (:sandbox/facts sandbox)
          eid (call "facts" "next-eid" facts0)
          facts1 (add-facts facts0 [[eid :sbx/kind "snapshot"]
                                    [eid :snapshot/hash hash]
                                    [eid :snapshot/program program]])
          last {:expr expr
                :value (when replay? (call "engine" "value" engine1))}
          sandbox' (assoc sandbox
                          :sandbox/files files
                          :sandbox/file-order paths
                          :sandbox/defs defs
                          :sandbox/engine engine1
                          :sandbox/facts facts1
                          :sandbox/now now
                          :sandbox/last last)]
      (append-event! sandbox' {:event/type :restore :snapshot/hash hash})
      [sandbox' {:snapshot/hash hash}])))

;; ---------------------------------------------------------------------------
;; reads

(defn output
  "All stdout lines captured by the sandbox engine since create (in order)."
  [sandbox]
  (vec (call "engine" "output" (:sandbox/engine sandbox))))

(defn- functions-from-program
  "Best-effort function index for the sandbox defs: [{:name \"f\" :params [\"x\"]} …]."
  [defs]
  (if (empty? defs)
    []
    (try
      (let [ast (call "code" "program-ast" (vec defs) "None")
            fs (call "code" "functions" (call "code" "ast-datoms" ast))]
        (vec (map (fn [f] {:name (str (:name f))
                           :params (mapv str (:params f))})
                  fs)))
      (catch Throwable _
        ;; fall back to structural parsing of each def source
        (vec (keep (fn [src]
                     (try
                       (let [d (call "code" "def->lambda" src)]
                         {:name (name (:name d))
                          :params (mapv name (:params (:ast d)))})
                       (catch Throwable _ nil)))
                   defs))))))

(defn functions
  "Functions defined by the sandbox's files: [{:name \"f\" :params [\"x\"]} …]
  in definition order."
  [sandbox]
  (functions-from-program (:sandbox/defs sandbox)))

(defn facts
  "The sandbox's append-only fact vector ([e a v t m] 5-tuples)."
  [sandbox]
  (:sandbox/facts sandbox))

;; ---------------------------------------------------------------------------
;; lifecycle

(defn close
  "Close the sandbox: :sandbox/status :closed, release the lease (holder
  releases -> \"released\", pending reclaim) and record both as facts. Closing a
  sandbox that is not :open returns it unchanged."
  [sandbox]
  (if (not= :open (:sandbox/status sandbox))
    sandbox
    (let [now (:sandbox/now sandbox)
          book (call "lease" "release"
                     (:sandbox/lease-book sandbox)
                     (:sandbox/lease sandbox)
                     (:sandbox/lease-holder sandbox)
                     now)
          st (call "lease" "state" book (:sandbox/lease sandbox))
          facts0 (:sandbox/facts sandbox)
          facts1 (add-facts facts0 [[(:sandbox/eid sandbox) :sbx/status "closed"]
                                    [(:sandbox/lease-eid sandbox) :lease/state (or st "released")]])
          sandbox' (assoc sandbox
                          :sandbox/status :closed
                          :sandbox/lease-book book
                          :sandbox/facts facts1)]
      (append-event! sandbox' {:event/type :close})
      sandbox')))

(defn renew-lease
  "Renew the sandbox lease at `now` (holder must match, must be before the cap).
  Advances the sandbox's logical clock to `now` and records the renewal fact
  when the lease is still granted. Returns sandbox'."
  [sandbox now]
  (let [book (call "lease" "renew"
                   (:sandbox/lease-book sandbox)
                   (:sandbox/lease sandbox)
                   (:sandbox/lease-holder sandbox)
                   now)
        st (call "lease" "state" book (:sandbox/lease sandbox))
        facts0 (:sandbox/facts sandbox)
        facts1 (if st
                 (add-facts facts0 [[(:sandbox/lease-eid sandbox) :lease/state st]])
                 facts0)
        sandbox' (assoc sandbox
                        :sandbox/lease-book book
                        :sandbox/facts facts1
                        :sandbox/now now)]
    (append-event! sandbox' {:event/type :lease/renew
                             :lease/id (:sandbox/lease sandbox)
                             :now now})
    sandbox'))

(defn lease-state
  "Judge the lease at `now` and return its state: \"granted\" | \"reclaimed\" |
  \"released\" | nil. Pure: the sandbox map is not modified (the next eval-expr at
  the same `now` is what flips :sandbox/status to :reclaimed and records it)."
  [sandbox now]
  (let [{:keys [book state]} (judged-lease sandbox now)]
    (or state (call "lease" "state" book (:sandbox/lease sandbox)))))
