(ns dao.sandbox.isolation
  "Process-isolated Python evaluation for dao.sandbox.

  One child JVM per worker, launched with ProcessBuilder:

    java -Xmx<memory-mb>m -XX:ActiveProcessorCount=1 -cp <classpath> clojure.main -m dao.sandbox.worker

  working directory = the sandbox dir. Frames are EDN maps, one per line, on
  the child's stdin/stdout (see dao.sandbox.worker). stderr is merged into
  stdout and every line not starting with `{` is ignored, so JVM/Timbre noise
  can never desynchronize the protocol.

  eval! serializes calls per worker (a lock on the handle), writes one
  {:op :eval} frame and waits for the matching reply on a future with the
  request timeout. On timeout the child is destroyed forcibly (SIGKILL via
  Process.destroyForcibly), :timeout true is reported, :restarts is
  incremented, and a fresh child is spawned lazily on the next eval. A child
  that dies mid-eval is reported as :error and likewise respawned lazily.

  The worker handle is a plain map with mutable state in an atom:
    {:name .. :dir .. :memory-mb .. :timeout-ms .. :mode :process
     :lock <Object> :state (atom {...})}

  :mode is :process whenever a child JVM could be spawned (the normal case).
  If spawning or the startup handshake fails, start falls back to :mode
  :in-process (documented fallback): eval-program runs in this JVM on a
  watchdog future, so a timed-out evaluation cannot be killed — only abandoned
  — and info reports the mode honestly. No hidden upgrade back to :process."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dao.sandbox.engine :as engine]
            [dao.sandbox.worker :as worker])
  (:import [java.io BufferedReader File InputStreamReader OutputStreamWriter PrintWriter]
           [java.util.concurrent Future TimeUnit TimeoutException]))

;; ---------------------------------------------------------------------------
;; small helpers

(defn- error-text
  "Human readable message from any Throwable; never blank, never nil."
  [^Throwable t]
  (let [m (ex-message t)]
    (if (str/blank? m)
      (let [s (str t)]
        (if (str/blank? s) (.getName (class t)) s))
      m)))

(defn- java-bin []
  (let [home (System/getProperty "java.home")
        f (when home (io/file home "bin" "java"))]
    (if (and f (.exists ^File f) (.canExecute ^File f))
      (.getAbsolutePath ^File f)
      "java")))

(defn- absolute-classpath
  "The parent's java.class.path with relative entries resolved against the
  parent's working directory. The child runs with cwd = sandbox dir, so
  relative entries like `src` would otherwise point at nothing."
  [base-dir]
  (let [sep (System/getProperty "path.separator")
        cp (System/getProperty "java.class.path" "")
        base (io/file base-dir)]
    (->> (str/split cp (re-pattern (java.util.regex.Pattern/quote sep)))
         (remove str/blank?)
         (map (fn [entry]
                (let [f (io/file entry)]
                  (.getAbsolutePath (if (.isAbsolute f) f (io/file base entry))))))
         (str/join sep))))

(defn- read-edn-line
  "Parse one protocol line (must start with `{`). Returns the map or nil."
  [s]
  (let [s (str/trim (str s))]
    (when (str/starts-with? s "{")
      (try
        (let [m (edn/read-string s)]
          (when (map? m) m))
        (catch Throwable _ nil)))))

;; ---------------------------------------------------------------------------
;; child process plumbing

(defn- spawn-process!
  "Start the child JVM. Returns {:process p :writer w :reader r :pid pid}."
  [worker]
  (let [dir (io/file (:dir worker))]
    (.mkdirs dir)
    (let [cmd [(java-bin)
               (str "-Xmx" (:memory-mb worker) "m")
               "-XX:ActiveProcessorCount=1"
               "-cp" (absolute-classpath (System/getProperty "user.dir"))
               "clojure.main" "-m" "dao.sandbox.worker"]
          pb (doto (ProcessBuilder. (into-array String cmd))
               (.directory dir)
               (.redirectErrorStream true))
          p (.start pb)
          writer (PrintWriter. (OutputStreamWriter. (.getOutputStream p) "UTF-8") true)
          reader (BufferedReader. (InputStreamReader. (.getInputStream p) "UTF-8"))]
      {:process p :writer writer :reader reader :pid (.pid ^Process p)})))

(defn- wait-ready!
  "Block until the child writes its {:ready true} frame. Ignores any line that
  is not a protocol map (Timbre banner etc.). Returns true on ready."
  [reader timeout-ms]
  (let [fut (future
              (loop []
                (let [line (try (.readLine ^BufferedReader reader)
                                (catch Throwable _ nil))]
                  (when line
                    (if-let [m (read-edn-line line)]
                      (if (:ready m) true (recur))
                      (recur))))))]
    (try
      (true? (deref fut timeout-ms false))
      (catch Throwable _ false))))

(defn- destroy-process!
  "Forcibly destroy the child, wait for it to exit, then close its pipes.
  Order matters: BufferedReader.close blocks on the read lock held by a
  readLine blocked on the pipe, so killing the process first unblocks the
  reader. Never throws."
  [{:keys [process writer reader]}]
  (try
    (when process
      (when (.isAlive ^Process process)
        (.destroyForcibly ^Process process))
      (.waitFor ^Process process 2000 TimeUnit/MILLISECONDS))
    (catch Throwable _ nil))
  (try (when writer (.close ^PrintWriter writer)) (catch Throwable _ nil))
  (try (when reader (.close ^BufferedReader reader)) (catch Throwable _ nil))
  nil)

(defn- current-live?
  [st]
  (let [^Process p (:process st)]
    (and p (.isAlive p))))

(defn- clear-process!
  "Kill the current child (if any) and forget it in the state atom."
  [worker]
  (let [st @(:state worker)]
    (when (:process st) (destroy-process! st))
    (swap! (:state worker) assoc :process nil :writer nil :reader nil :pid nil)
    nil))

(defn- ensure-process!
  "Make sure a live, ready child exists. Spawns one if needed (lazily, after a
  timeout or crash). Returns the updated state map."
  [worker]
  (let [st @(:state worker)]
    (if (current-live? st)
      st
      (let [spawned (spawn-process! worker)]
        (when-not (wait-ready! (:reader spawned) 20000)
          (destroy-process! spawned)
          (throw (ex-info "worker child did not become ready"
                          {:name (:name worker) :dir (:dir worker)})))
        (swap! (:state worker) merge spawned)
        @(:state worker)))))

(defn- read-response
  "Read stdout lines until the protocol frame with :id = id arrives. Returns
  the map, or nil on EOF / broken pipe. Ignores non-protocol noise."
  [^BufferedReader reader id]
  (loop []
    (let [line (try (.readLine reader) (catch Throwable _ nil))]
      (when line
        (if-let [m (read-edn-line line)]
          (if (= (:id m) id)
            m
            (recur))
          (recur))))))

;; ---------------------------------------------------------------------------
;; process-mode evaluation

(defn- timeout-result [timeout-ms t0]
  {:status :error
   :value nil
   :error (str "timeout after " timeout-ms " ms")
   :output []
   :ms (max 0 (- (System/currentTimeMillis) t0))
   :timeout true})

(defn- eval-process!
  [worker req timeout-ms]
  (let [t0 (System/currentTimeMillis)]
    (try
      (ensure-process! worker)
      (let [st @(:state worker)
            id (inc (long (or (:seq st) 0)))
            _ (swap! (:state worker) assoc :seq id)
            frame {:op :eval
                   :source-path (:source-path req)
                   :id id
                   :defs (vec (or (:defs req) []))
                   :expr (if (nil? (:expr req)) "None" (str (:expr req)))}
            ^PrintWriter w (:writer st)
            ^BufferedReader r (:reader st)]
        (try
          (.println w (pr-str frame))
          (.flush w)
          (catch Throwable t
            (clear-process! worker)
            (throw t)))
        (let [^Future fut (future (read-response r id))
              resp (try
                     (.get fut timeout-ms TimeUnit/MILLISECONDS)
                     (catch TimeoutException _ ::timeout)
                     (catch Throwable _ ::crash))]
          (cond
            (map? resp)
            {:status (keyword (or (:status resp) "error"))
             :value (worker/sanitize-value (:value resp))
             :error (:error resp)
             :output (vec (or (:output resp) []))
             :ms (if (number? (:ms resp))
                   (long (:ms resp))
                   (max 0 (- (System/currentTimeMillis) t0)))
             :timeout false}

            (= ::timeout resp)
            (do
              (try (.cancel fut true) (catch Throwable _ nil))
              (clear-process! worker)
              (swap! (:state worker) update :restarts (fnil inc 0))
              (timeout-result timeout-ms t0))

            :else
            (do
              (clear-process! worker)
              {:status :error
               :value nil
               :error "worker process exited unexpectedly"
               :output []
               :ms (max 0 (- (System/currentTimeMillis) t0))
               :timeout false}))))
      (catch Throwable t
        (let [msg (error-text t)]
          ;; never poison the worker for later evals
          (try (clear-process! worker) (catch Throwable _ nil))
          {:status :error
           :value nil
           :error (str "worker failure: " msg)
           :output []
           :ms (max 0 (- (System/currentTimeMillis) t0))
           :timeout false})))))

;; ---------------------------------------------------------------------------
;; in-process fallback (only when the child JVM cannot be spawned)

(defn- eval-in-process!
  "Documented fallback: evaluate on this JVM's engine on a future with a wait
  timeout. A hung evaluation cannot be killed — it is abandoned and keeps
  running until the JVM exits. Reported honestly via info :mode :in-process."
  [worker req timeout-ms]
  (if (:stopped @(:state worker))
    {:status :error
     :value nil
     :error "worker is stopped"
     :output []
     :ms 0
     :timeout false}
    (let [ea (:engine worker)
          defs (vec (or (:defs req) []))
          expr (if (nil? (:expr req)) "None" (str (:expr req)))
          t0 (System/currentTimeMillis)
          fut (future
                (let [e0 @ea
                      e1 (try
                           (engine/eval-program e0 defs expr)
                           (catch Throwable t
                             (assoc e0 :engine/status :error :engine/error (error-text t))))
                      out-all (vec (or (engine/output e1) []))
                      out0 (vec (or (engine/output e0) []))
                      new-out (if (>= (count out-all) (count out0))
                                (subvec out-all (min (count out0) (count out-all)))
                                out-all)
                      ok? (= :ok (engine/status e1))]
                  (reset! ea e1)
                  {:status (if ok? :ok :error)
                   :value (when ok? (worker/sanitize-value (engine/value e1)))
                   :error (when-not ok? (or (engine/error-message e1) "eval error"))
                   :output new-out
                   :ms (max 0 (- (System/currentTimeMillis) t0))
                   :timeout false}))
          res (try
                (deref fut timeout-ms ::timeout)
                (catch Throwable _ ::timeout))]
      (if (= ::timeout res)
        (do
          (swap! (:state worker) update :restarts (fnil inc 0))
          (timeout-result timeout-ms t0))
        res))))

;; ---------------------------------------------------------------------------
;; public API

(defn start
  "Start a worker. opts: {:name \"s1\" :dir \"/path\" :memory-mb 192 :timeout-ms 3000}
  (defaults: name \"worker\", dir a fresh temp dir, memory-mb 192, timeout-ms 3000,
  dir created if missing). Spawns the child JVM and waits for its ready frame;
  if that fails, falls back to :mode :in-process and says so in info."
  [{:keys [name dir memory-mb timeout-ms]
    :or {memory-mb 192 timeout-ms 3000}}]
  (let [dir (str (or dir
                     (str (System/getProperty "java.io.tmpdir")
                          "/dao-sandbox-worker-" (or name "w") "-" (System/currentTimeMillis))))
        handle {:name (or name "worker")
                :dir dir
                :memory-mb memory-mb
                :timeout-ms timeout-ms
                :mode :process
                :lock (Object.)
                :state (atom {:process nil :writer nil :reader nil :pid nil
                              :restarts 0 :seq 0 :stopped false})}]
    (try
      (try (.mkdirs ^File (io/file dir)) (catch Throwable _ nil))
      (ensure-process! handle)
      handle
      (catch Throwable t
        ;; documented fallback: could not spawn the child JVM here
        (assoc handle
               :mode :in-process
               :engine (atom (engine/create))
               :spawn-error (error-text t))))))

(defn eval!
  "Evaluate {:defs [def-source ...] :expr \"..\" :timeout-ms n} on `worker`.
  Returns {:status :ok|:error :value v :error s :output [line ...] :ms n
  :timeout bool}. On timeout the child is killed, :timeout true is returned,
  and the next eval! respawns a fresh child lazily. Never throws."
  [worker req]
  (let [req (or req {})
        timeout-ms (or (:timeout-ms req) (:timeout-ms worker) 3000)]
    (locking (:lock worker)
      (if (= :in-process (:mode worker))
        (eval-in-process! worker req timeout-ms)
        (eval-process! worker req timeout-ms)))))

(defn stop!
  "Forcibly destroy the child JVM (destroyForcibly + wait) and close its pipes.
  Idempotent. Safe on a handle whose child already died or timed out."
  [worker]
  (when worker
    (swap! (:state worker) assoc :stopped true)
    (clear-process! worker))
  nil)

(defn alive?
  "True when the worker's child JVM is running (or, for the :in-process
  fallback, until stop! is called)."
  [worker]
  (let [st @(:state worker)]
    (if (= :in-process (:mode worker))
      (not (:stopped st))
      (boolean (current-live? st)))))

(defn info
  "Worker facts: {:pid .. :mode :process|:in-process :memory-mb .. :timeout-ms ..
  :restarts n:}. :pid is nil while no child is running."
  [worker]
  (let [st @(:state worker)]
    {:pid (when (current-live? st) (:pid st))
     :mode (:mode worker)
     :memory-mb (:memory-mb worker)
     :timeout-ms (:timeout-ms worker)
     :restarts (or (:restarts st) 0)}))