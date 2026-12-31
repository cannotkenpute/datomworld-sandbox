(ns dao.sandbox.worker
  "Child JVM for process-isolated evaluation (see dao.sandbox.isolation).

  Launched by the supervisor as

    java -Xmx<mb>m -XX:ActiveProcessorCount=1 -cp <cp> clojure.main -m dao.sandbox.worker

  with its working directory set to the sandbox dir. Protocol: line-delimited
  EDN maps on stdin/stdout.

    in   {:op :eval :id n :defs [\"def f(x): return x + 1\" ...] :expr \"f(1)\"}
         {:op :stop :id n}
    out  {:id 0 :op :ready :ready true}                       ; once, after load
         {:id n :status :ok|:error :value v :error s :output [line ...] :ms ms}

  Any stdout line that does not start with `{` (Timbre banners, JVM warnings,
  stack traces from a broken load) is ignored by the supervisor, so nothing
  here needs to silence the JVM. The engine is created once per worker and
  reused for every eval; each reply carries only the output lines produced by
  that eval (the engine's stdout stream is cumulative, so we slice by the
  previous count).

  Values are sanitized before leaving the process: closure maps become
  {:type \"closure\" :params [..]} (the body/env AST never crosses the process
  boundary), everything else is reduced to EDN-safe data or a string."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dao.sandbox.engine :as engine]
            [dao.sandbox.languages :as languages]
            [dao.sandbox.yinbox :as box])
  (:import [java.io BufferedReader InputStreamReader OutputStreamWriter PrintWriter]))

;; ---------------------------------------------------------------------------
;; value sanitization

(defn sanitize-key
  "Make a map key EDN-safe (keywords/strings/numbers/booleans kept; everything
  else stringified)."
  [k]
  (cond
    (or (keyword? k) (string? k) (number? k) (boolean? k)) k
    (symbol? k) (str k)
    (nil? k) nil
    :else (try (str k) (catch Throwable _ nil))))

(defn- closure?
  "True for a Yin/Yang closure value: a map tagged :closure (or \"closure\")
  carrying :params. Never inspects or copies :body / :env."
  [v]
  (and (map? v)
       (or (= :closure (:type v)) (= "closure" (:type v)))
       (contains? v :params)))

(defn sanitize-value
  "Reduce an engine value to EDN-safe data. Closures become
  {:type \"closure\" :params [..]}; maps/vectors/sets are walked; scalars pass
  through; anything else is stringified (nil on failure). Never throws."
  [v]
  (cond
    (nil? v) v
    (or (string? v) (boolean? v) (keyword? v) (number? v)) v
    (symbol? v) (str v)
    (char? v) (str v)
    (closure? v) {:type "closure"
                  :params (mapv (fn [p] (if (or (symbol? p) (keyword? p)) (name p) (str p)))
                                (or (:params v) []))}
    (map? v) (try
               (reduce-kv (fn [m k x] (assoc m (sanitize-key k) (sanitize-value x))) {} v)
               (catch Throwable _ (try (str v) (catch Throwable _ nil))))
    (vector? v) (try (mapv sanitize-value v) (catch Throwable _ (try (str v) (catch Throwable _ nil))))
    (set? v) (try (into #{} (map sanitize-value) v) (catch Throwable _ (try (str v) (catch Throwable _ nil))))
    (sequential? v) (try (mapv sanitize-value v) (catch Throwable _ (try (str v) (catch Throwable _ nil))))
    :else (try (str v) (catch Throwable _ nil))))

;; ---------------------------------------------------------------------------
;; protocol

(defn- error-text
  "Human readable message from any Throwable; never blank, never nil."
  [^Throwable t]
  (let [m (ex-message t)]
    (if (str/blank? m)
      (let [s (str t)]
        (if (str/blank? s) (.getName (class t)) s))
      m)))

(defn- emit
  "Write one EDN frame as a single line and flush. Returns false if the pipe
  is gone (supervisor killed us), true otherwise."
  [^PrintWriter out m]
  (try
    (.println out (pr-str m))
    (.flush out)
    true
    (catch Throwable _ false)))

(defn eval-frame
  "Evaluate one {:op :eval :id .. :defs [..] :expr \"..\"} frame on `engine`.
  `out-count` is how many stdout lines the engine had emitted before this
  frame. Returns {:engine e' :out-count n' :reply m}. Never throws."
  [engine out-count frame]
  (let [t0 (System/currentTimeMillis)
        id (:id frame)
        defs (vec (or (:defs frame) []))
        expr (if (nil? (:expr frame)) "None" (str (:expr frame)))
        engine1 (try
                  (engine/eval-program engine defs expr)
                  (catch Throwable t
                    (assoc engine
                           :engine/status :error
                           :engine/error (error-text t)
                           :engine/value nil)))
        out-all (vec (or (engine/output engine1) []))
        new-out (if (>= (count out-all) out-count)
                  (subvec out-all (min out-count (count out-all)))
                  out-all)
        ok? (= :ok (engine/status engine1))
        value (when ok? (sanitize-value (engine/value engine1)))
        err (when-not ok?
              (or (engine/error-message engine1) "eval error"))
        reply {:id id
               :status (if ok? :ok :error)
               :value value
               :error err
               :output (vec new-out)
               :ms (max 0 (- (System/currentTimeMillis) t0))}]
    {:engine engine1
     :out-count (count out-all)
     :reply reply}))

(defn run
  "Read EDN frames from `in`, answer on `out`, until EOF or {:op :stop}."
  [^BufferedReader in ^PrintWriter out]
  (emit out {:id 0 :op :ready :ready true})
  (loop [engine (engine/create) out-count 0]
    (let [line (try (.readLine in) (catch Throwable _ nil))]
      (if (nil? line)
        nil
        (let [s (str/trim line)
              frame (when (str/starts-with? s "{")
                      (try (edn/read-string s) (catch Throwable _ nil)))]
          (cond
            (not (map? frame)) (recur engine out-count)

            (= :stop (:op frame))
            (do (emit out {:id (:id frame) :status :ok :stopped true})
                nil)

            (and (= :eval (:op frame)) (:source-path frame))
            (let [start (System/currentTimeMillis)
                  result (if (box/selected?)
                           (if (str/ends-with? (str/lower-case (:source-path frame)) ".py")
                             (update (box/eval-source (:expr frame)) :status keyword)
                             {:status :error :output [] :error "python.box requires a .py file"})
                           (languages/evaluate (:source-path frame) (:expr frame)))]
              (when (emit out (assoc result :id (:id frame) :ms (- (System/currentTimeMillis) start)))
                (recur engine out-count)))

            (= :eval (:op frame))
            (let [{:keys [engine out-count reply]} (eval-frame engine out-count frame)]
              (if (emit out reply)
                (recur engine out-count)
                nil))

            :else (recur engine out-count)))))))

(defn -main
  "Entry point: serve frames on stdin/stdout until EOF or :stop."
  [& _]
  (let [in (BufferedReader. (InputStreamReader. System/in "UTF-8"))
        out (PrintWriter. (OutputStreamWriter. System/out "UTF-8") true)]
    (try
      (run in out)
      (catch Throwable _ nil)
      (finally
        (try (.flush out) (catch Throwable _ nil))
        (try (shutdown-agents) (catch Throwable _ nil)))))
  nil)