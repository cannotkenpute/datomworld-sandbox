(ns dao.sandbox.cli
  "Command line for the dao.sandbox prototype:

    clojure -M:run demo
    clojure -M:run eval \"<python>\"
    clojure -M:run snapshot
    clojure -M:run query [datalog]

  Honest scope: this is a rough prototype. A \"sandbox\" is in-process state on a
  single JVM — the isolation boundary is a seam, not a feature. The CLI is the
  impure edge (it reads the clock and makes directories); every module it calls
  takes `now` explicitly.

  Other namespaces are resolved lazily with `requiring-resolve` so this
  namespace always loads, even while the other modules are still being written;
  missing modules are reported instead of blowing up at compile time."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; module discovery
;; ---------------------------------------------------------------------------

(def required-namespaces
  '[dao.sandbox.facts dao.sandbox.jing dao.sandbox.space dao.sandbox.lease
    dao.sandbox.shibi dao.sandbox.code dao.sandbox.engine dao.sandbox.snapshot
    dao.sandbox.events dao.sandbox.runtime dao.sandbox.render])

(defn loadable? [ns-sym]
  (try (require ns-sym) true (catch Throwable _ false)))

(defn missing-namespaces []
  (vec (remove loadable? required-namespaces)))

(defn- f
  "Resolve a fully qualified var; nil when its namespace (or the var) is absent."
  [sym]
  (when (loadable? (symbol (namespace sym)))
    (try (requiring-resolve sym) (catch Throwable _ nil))))

;; ---------------------------------------------------------------------------
;; small I/O helpers (the impure edge)
;; ---------------------------------------------------------------------------

(defn- scratch-root []
  (or (System/getenv "TMPDIR") "/home/kshen/.hermes/cache/scratch"))

(defn scratch-dir [label]
  (let [d (java.io.File. (java.io.File. (scratch-root))
                         (str "dao-sandbox-" label "-" (System/nanoTime)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(defn describe
  "Bounded, plain-data rendering of a value for printing. Closure/VM maps and
  large vectors are summarized by :type/shape: raw VM values can be enormous."
  [v]
  (cond
    (nil? v) nil
    (or (boolean? v) (number? v) (keyword? v) (symbol? v)) v
    (string? v) (if (> (count v) 120) (str (subs v 0 120) "…") v)
    (map? v) (cond
               (keyword? (:type v)) {:type (:type v) :shape :vm-value}
               (> (count v) 24) {:map-count (count v) :keys (vec (take 8 (keys v)))}
               :else (into {} (map (fn [[k x]] [k (describe x)])) v))
    (vector? v) (if (> (count v) 12)
                  {:vector-count (count v) :first (describe (first v))}
                  (mapv describe v))
    (set? v) (if (> (count v) 12)
               {:set-count (count v)}
               (into #{} (map describe) v))
    (sequential? v) {:seq-count (count v)}
    :else (str "#<" (.getName (class v)) ">")))

(defn- say [quiet & xs]
  (when-not quiet
    (println (str/join " " (map #(if (string? %) % (pr-str %)) xs)))))

(defn- attempt
  "Run thunk; return {:ok true :value v} or {:ok false :error \"...\"}."
  [thunk]
  (try
    {:ok true :value (thunk)}
    (catch Throwable t
      {:ok false :error (str (.getName (class t)) ": " (.getMessage t))})))

(defn- drain-events [handle]
  (let [cursor (f 'dao.sandbox.events/cursor)
        next! (f 'dao.sandbox.events/next!)]
    (loop [c (cursor handle) acc [] n 0]
      (if (>= n 256)
        acc
        (let [r (next! handle c)]
          (if (= :ok (:outcome r))
            (recur (:cursor r) (conj acc (:value r)) (inc n))
            acc))))))

;; ---------------------------------------------------------------------------
;; demo
;; ---------------------------------------------------------------------------

(def demo-file
  "def f(x): return x + 10\ndef g(x): return f(x) * 2")

(defn demo
  "Run the whole sandbox story, print a readable narrative, and return a summary
  map. Pass {:now .. :dir .. :quiet true} for deterministic/test runs."
  ([] (demo {}))
  ([{:keys [now dir quiet] :or {now 1700000000000}}]
   (let [now (long (or now 1700000000000))
         missing (missing-namespaces)]
     (if (seq missing)
       (do
         (println "dao.sandbox demo — missing namespaces:")
         (doseq [m missing] (println "  -" m))
         {:ok false :missing missing})
       (let [rt-create (f 'dao.sandbox.runtime/create)
             rt-put (f 'dao.sandbox.runtime/put-file)
             rt-eval (f 'dao.sandbox.runtime/eval-expr)
             rt-snap! (f 'dao.sandbox.runtime/snapshot!)
             rt-restore (f 'dao.sandbox.runtime/restore)
             rt-output (f 'dao.sandbox.runtime/output)
             rt-renew (f 'dao.sandbox.runtime/renew-lease)
             rt-lease-state (f 'dao.sandbox.runtime/lease-state)
             lease-grant (f 'dao.sandbox.lease/grant)
             lease-renew (f 'dao.sandbox.lease/renew)
             lease-judge (f 'dao.sandbox.lease/judge)
             lease-state (f 'dao.sandbox.lease/state)
             shibi-mint (f 'dao.sandbox.shibi/mint)
             shibi-allows? (f 'dao.sandbox.shibi/allows?)
             space-create (f 'dao.sandbox.space/create)
             space-write! (f 'dao.sandbox.space/write!)
             space-all (f 'dao.sandbox.space/all)
             space-match (f 'dao.sandbox.space/match)
             jing-create (f 'dao.sandbox.jing/create)
             jing-put! (f 'dao.sandbox.jing/put!)
             jing-list (f 'dao.sandbox.jing/list-hashes)
             facts-query (f 'dao.sandbox.facts/query)
             snapshot-verify (f 'dao.sandbox.snapshot/verify)
             render-frame (f 'dao.sandbox.render/frame)
             render-frame-lines (f 'dao.sandbox.render/frame-lines)
             render-text (f 'dao.sandbox.render/render-text)
             dir (or dir (scratch-dir "demo"))
             ;; 1. sandbox, file with defs, two evals, snapshot
             s1 (attempt
                  (fn []
                    (let [sbx0 (rt-create {:name "alpha" :owner "me" :dir dir :now now})
                          sbx1 (rt-put sbx0 "main.py" demo-file)
                          [sbx2 r1] (rt-eval sbx1 "g(5)")
                          [sbx3 r2] (rt-eval sbx2 "print(g(6))")
                          [sbx4 snap] (rt-snap! sbx3)]
                      {:sandbox sbx4 :r1 r1 :r2 r2 :snap snap})))
             v1 (:value s1)
             sbx (:sandbox v1)
             snap-hash (get-in v1 [:snap :snapshot/hash])
             ;; 2. restore into a new sandbox, eval, lease renew + expire
             s2 (attempt
                  (fn []
                    (let [live (try (boolean (snapshot-verify (:sandbox/jing sbx) snap-hash))
                                    (catch Throwable _ false))
                          beta0 (rt-create {:name "beta" :owner "me" :dir dir :now now})
                          [beta1 restored] (rt-restore beta0 snap-hash)
                          [beta2 r4] (rt-eval beta1 "g(2)")
                          beta3 (rt-renew beta2 (+ now 250))]
                      {:restored-hash (:snapshot/hash restored)
                       :result r4
                       :verified live
                       :lease-granted (rt-lease-state beta3 (+ now 250))
                       :lease-expired (rt-lease-state beta3 (+ now 3600000000))})))
             v2 (:value s2)
             ;; 3. lease module judge: :silence reclaim
             s3 (attempt
                  (fn []
                    (let [b0 (lease-grant {} {:lease/id "demo-lease" :lease/holder "me"
                                              :lease/duration-ms 1000 :lease/max-tenure-ms 60000}
                                          now)
                          b1 (lease-renew b0 "demo-lease" "me" (+ now 500))
                          before (lease-state b1 "demo-lease")
                          judged (lease-judge b1 (+ now 500 1500))]
                      {:before before
                       :reclaimed (:reclaimed judged)
                       :after (lease-state (:book judged) "demo-lease")})))
             v3 (:value s3)
             ;; 4. shibi tokens + runtime enforcement
             s4 (attempt
                  (fn []
                    (let [secret "demo-secret"
                          t-read (shibi-mint {:issuer "me" :grantee "me" :caps #{:sandbox/read}
                                              :secret secret :expires-at (+ now 3600000)})
                          t-eval (shibi-mint {:issuer "me" :grantee "me"
                                              :caps #{:sandbox/read :sandbox/eval}
                                              :secret secret :expires-at (+ now 3600000)})
                          denied (try (let [[_ r] (rt-eval sbx "1 + 2" {:token t-read})] r)
                                      (catch Throwable t {:status :error :error (str t)}))
                          allowed (try (let [[_ r] (rt-eval sbx "1 + 2" {:token t-eval})] r)
                                       (catch Throwable t {:status :error :error (str t)}))]
                      {:read-can-eval (shibi-allows? t-read :sandbox/eval now)
                       :eval-can-eval (shibi-allows? t-eval :sandbox/eval now)
                       :denied-status (:status denied)
                       :denied (not= :ok (:status denied))
                       :allowed-status (:status allowed)
                       :allowed (= :ok (:status allowed))
                       :allowed-value (:value allowed)})))
             v4 (:value s4)
             ;; 5. events cursor reads stdout
             s5 (attempt
                  (fn []
                    (let [vals (drain-events (:sandbox/events sbx))]
                      {:count (count vals)
                       :values (mapv describe (take 6 vals))
                       :contains-output (boolean (some #(str/includes? (pr-str %) "32") vals))})))
             v5 (:value s5)
             ;; 6. space task post / claim + match
             s6 (attempt
                  (fn []
                    (let [sp0 (space-create)
                          sp1 (space-write! sp0 "planner" ["task" "t1" :open])
                          sp2 (space-write! sp1 "worker" ["claim" "t1" "worker"])]
                      {:tuples (count (space-all sp2))
                       :matched (count (space-match sp2 ["task" '_ :open]))})))
             v6 (:value s6)
             ;; 7. jing dedupe
             s7 (attempt
                  (fn []
                    (let [jg (jing-create (scratch-dir "demo-jing"))
                          p1 (jing-put! jg "demo-content")
                          p2 (jing-put! jg "demo-content")]
                      {:hash (:hash p1)
                       :deduped (and (= (:hash p1) (:hash p2))
                                     (= 1 (count (jing-list jg))))})))
             v7 (:value s7)
             ;; 8. facts query finds the evals
             s8 (attempt
                  (fn []
                    (let [fcts (:sandbox/facts sbx)
                          rows (facts-query fcts '[:find ?e ?src :where [?e :eval/source ?src]])
                          vals (facts-query fcts '[:find ?v :where [?e :eval/value ?v]])]
                      {:count (count fcts)
                       :evals (count rows)
                       :sources (vec (sort (map second rows)))
                       :found-30 (boolean (some #(= 30 (first %)) vals))})))
             v8 (:value s8)
             ;; 9. render the captured output
             s9 (attempt
                  (fn []
                    (let [out (vec (rt-output sbx))
                          lines (if (seq out) out (vec (or (get-in v1 [:r2 :output]) ["32"])))
                          frame (render-frame lines)
                          back (vec (render-frame-lines frame))
                          text (render-text lines)]
                      {:lines lines
                       :roundtrip (= (mapv str lines) (mapv str back))
                       :text-contains-output (boolean (some #(str/includes? text %) lines))})))
             v9 (:value s9)
             steps [s1 s2 s3 s4 s5 s6 s7 s8 s9]
             step-names [:sandbox :restore :lease :token :events :space :jing :facts :render]
             errors (into {} (for [[k st] (map vector step-names steps)
                                   :when (not (:ok st))]
                               [k (:error st)]))
             summary
             {:ok (every? :ok steps)
              :missing []
              :sandbox {:name "alpha" :owner "me" :file "main.py" :dir dir}
              :evals [{:expr "g(5)"
                       :status (get-in v1 [:r1 :status])
                       :value (get-in v1 [:r1 :value])
                       :output (get-in v1 [:r1 :output])}
                      {:expr "print(g(6))"
                       :status (get-in v1 [:r2 :status])
                       :value (get-in v1 [:r2 :value])
                       :output (get-in v1 [:r2 :output])}]
              :snapshot {:hash snap-hash
                         :size (get-in v1 [:snap :snapshot/size])
                         :verified (:verified v2)}
              :restore {:status (get-in v2 [:result :status])
                        :value (get-in v2 [:result :value])
                        :restored-hash (:restored-hash v2)}
              :lease {:runtime-granted (:lease-granted v2)
                      :runtime-expired (:lease-expired v2)
                      :module-before (:before v3)
                      :reclaimed (:reclaimed v3)
                      :module-after (:after v3)}
              :token {:read-can-eval (:read-can-eval v4)
                      :eval-can-eval (:eval-can-eval v4)
                      :denied (:denied v4)
                      :allowed (:allowed v4)
                      :denied-status (:denied-status v4)
                      :allowed-status (:allowed-status v4)
                      :allowed-value (:allowed-value v4)}
              :events {:count (:count v5)
                       :values (:values v5)
                       :contains-output (:contains-output v5)}
              :space {:tuples (:tuples v6) :matched (:matched v6)}
              :jing {:hash (:hash v7) :deduped (:deduped v7)}
              :facts {:count (:count v8)
                      :evals (:evals v8)
                      :sources (:sources v8)
                      :found-30 (:found-30 v8)}
              :render {:lines (:lines v9)
                       :roundtrip (:roundtrip v9)
                       :text-contains-output (:text-contains-output v9)}
              :errors errors}]
         ;; readable narrative
         (say quiet "== dao.sandbox demo ==")
         (say quiet "sandbox   alpha (owner me) at" dir)
         (say quiet "eval 1    g(5)         =>" (get-in summary [:evals 0 :status])
              (pr-str (describe (get-in summary [:evals 0 :value]))))
         (say quiet "eval 2    print(g(6))  =>" (get-in summary [:evals 1 :status])
              "output" (pr-str (describe (get-in summary [:evals 1 :output]))))
         (say quiet "snapshot  =>" (str snap-hash) "verified" (str (get-in summary [:snapshot :verified])))
         (say quiet "restore   g(2)         =>" (get-in summary [:restore :status])
              (pr-str (describe (get-in summary [:restore :value]))))
         (say quiet "lease     runtime granted:" (str (get-in summary [:lease :runtime-granted]))
              "expired:" (str (get-in summary [:lease :runtime-expired])))
         (say quiet "lease     judge reclaimed:" (pr-str (describe (get-in summary [:lease :reclaimed])))
              "before:" (str (get-in summary [:lease :module-before]))
              "after:" (str (get-in summary [:lease :module-after])))
         (say quiet "token     read-can-eval:" (str (get-in summary [:token :read-can-eval]))
              "eval-can-eval:" (str (get-in summary [:token :eval-can-eval]))
              "denied:" (pr-str (describe (get-in summary [:token :denied-status])))
              "allowed:" (pr-str (describe (get-in summary [:token :allowed-status]))))
         (say quiet "events    count:" (str (get-in summary [:events :count]))
              "contains-output:" (str (get-in summary [:events :contains-output])))
         (say quiet "space     tuples:" (str (get-in summary [:space :tuples]))
              "matched:" (str (get-in summary [:space :matched])))
         (say quiet "jing      hash:" (str (get-in summary [:jing :hash]))
              "deduped:" (str (get-in summary [:jing :deduped])))
         (say quiet "facts     count:" (str (get-in summary [:facts :count]))
              "evals:" (str (get-in summary [:facts :evals]))
              "sources:" (pr-str (describe (get-in summary [:facts :sources])))
              "found-30:" (str (get-in summary [:facts :found-30])))
         (say quiet "render    lines:" (pr-str (describe (get-in summary [:render :lines])))
              "roundtrip:" (str (get-in summary [:render :roundtrip])))
         (when (seq errors)
           (say quiet "errors    " (pr-str errors)))
         summary)))))

;; ---------------------------------------------------------------------------
;; eval / snapshot / query commands
;; ---------------------------------------------------------------------------

(defn run-eval
  "Evaluate one Python expression in a fresh sandbox. Returns a small summary."
  ([] (run-eval {}))
  ([{:keys [src now dir quiet]}]
   (let [src (or src "1 + 2")
         now (long (or now 1700000000000))
         missing (missing-namespaces)]
     (if (seq missing)
       (do (println "missing namespaces:" (str/join ", " missing))
           {:ok false :missing missing})
       (let [res (attempt
                  (fn []
                    (let [create (f 'dao.sandbox.runtime/create)
                          eval-expr (f 'dao.sandbox.runtime/eval-expr)
                          sbx (create {:name "cli-eval" :owner "cli"
                                       :dir (or dir (scratch-dir "eval")) :now now})
                          [_ r] (eval-expr sbx src)]
                      r)))]
         (if (:ok res)
           (let [r (:value res)]
             (say quiet "eval:  " src)
             (say quiet "status:" (pr-str (:status r)))
             (say quiet "value: " (pr-str (describe (:value r))))
             (when (seq (:output r))
               (say quiet "output:" (pr-str (describe (:output r)))))
             (when (:error r) (say quiet "error: " (:error r)))
             {:ok (= :ok (:status r))
              :status (:status r)
              :value (:value r)
              :output (:output r)
              :error (:error r)})
           (do (say quiet "error:" (:error res))
               {:ok false :error (:error res)})))))))

(defn run-snapshot
  "Snapshot + restore round trip: put main.py, eval g(5), snapshot, restore into a
  new sandbox, eval g(6)."
  ([] (run-snapshot {}))
  ([{:keys [now dir quiet]}]
   (let [now (long (or now 1700000000000))
         missing (missing-namespaces)]
     (if (seq missing)
       (do (println "missing namespaces:" (str/join ", " missing))
           {:ok false :missing missing})
       (let [res (attempt
                  (fn []
                    (let [create (f 'dao.sandbox.runtime/create)
                          put (f 'dao.sandbox.runtime/put-file)
                          eval-expr (f 'dao.sandbox.runtime/eval-expr)
                          snap! (f 'dao.sandbox.runtime/snapshot!)
                          restore (f 'dao.sandbox.runtime/restore)
                          verify (f 'dao.sandbox.snapshot/verify)
                          dir (or dir (scratch-dir "cli-snapshot"))
                          sbx (create {:name "snapshot-demo" :owner "cli" :dir dir :now now})
                          sbx (put sbx "main.py" demo-file)
                          [sbx r1] (eval-expr sbx "g(5)")
                          [sbx2 snap] (snap! sbx)
                          h (:snapshot/hash snap)
                          verified (try (boolean (verify (:sandbox/jing sbx2) h))
                                        (catch Throwable _ false))
                          beta (create {:name "restored" :owner "cli" :dir dir :now now})
                          [beta1 restored] (restore beta h)
                          [_ r2] (eval-expr beta1 "g(6)")]
                      {:value (:value r1)
                       :snapshot/hash h
                       :verified verified
                       :restored-hash (:snapshot/hash restored)
                       :restored-value (:value r2)})))]
         (if (:ok res)
           (let [v (:value res)]
             (say quiet "snapshot:" (:snapshot/hash v) "verified:" (str (:verified v)))
             (say quiet "eval g(5) =>" (pr-str (describe (:value v))))
             (say quiet "restore  hash:" (:restored-hash v)
                  "eval g(6) =>" (pr-str (describe (:restored-value v))))
             (merge {:ok true} v))
           (do (say quiet "error:" (:error res))
               {:ok false :error (:error res)})))))))

(defn run-query
  "Create a sandbox, run a couple of evals, then run a Datalog query over its
  facts. `datalog` may be a string (read with read-string) or a query form."
  ([] (run-query {}))
  ([{:keys [now dir datalog quiet]}]
   (let [now (long (or now 1700000000000))
         missing (missing-namespaces)]
     (if (seq missing)
       (do (println "missing namespaces:" (str/join ", " missing))
           {:ok false :missing missing})
       (let [res (attempt
                  (fn []
                    (let [create (f 'dao.sandbox.runtime/create)
                          put (f 'dao.sandbox.runtime/put-file)
                          eval-expr (f 'dao.sandbox.runtime/eval-expr)
                          query (f 'dao.sandbox.facts/query)
                          dir (or dir (scratch-dir "cli-query"))
                          sbx (create {:name "query-demo" :owner "cli" :dir dir :now now})
                          sbx (put sbx "main.py" demo-file)
                          [sbx _] (eval-expr sbx "g(5)")
                          [sbx _] (eval-expr sbx "print(g(6))")
                          fcts (:sandbox/facts sbx)
                          q (cond
                              (nil? datalog) '[:find ?e ?s ?src
                                               :where [?e :eval/status ?s]
                                                      [?e :eval/source ?src]]
                              (string? datalog) (read-string datalog)
                              :else datalog)
                          rows (query fcts q)]
                      {:query q
                       :facts (count fcts)
                       :count (count rows)
                       :tuples (vec (take 20 (sort-by pr-str rows)))})))]
         (if (:ok res)
           (let [v (:value res)]
             (say quiet "query:" (pr-str (:query v)))
             (say quiet "facts:" (str (:facts v)) "rows:" (str (:count v)))
             (doseq [row (:tuples v)]
               (say quiet "  " (pr-str (describe row))))
             (merge {:ok true} v))
           (do (say quiet "error:" (:error res))
               {:ok false :error (:error res)})))))))

;; ---------------------------------------------------------------------------
;; entry point
;; ---------------------------------------------------------------------------

(defn print-usage []
  (println "dao.sandbox CLI")
  (println "  clojure -M:run demo              # the whole story")
  (println "  clojure -M:run eval \"<python>\"    # evaluate a Python expression")
  (println "  clojure -M:run snapshot          # snapshot + restore round trip")
  (println "  clojure -M:run query [datalog]   # Datalog query over the sandbox facts"))

(defn -main [& args]
  (let [[cmd & more] args
        result (try
                 (case (or cmd "help")
                   "demo" (demo)
                   "eval" (run-eval {:src (or (first more) "1 + 2")})
                   "snapshot" (run-snapshot)
                   "query" (run-query {:datalog (second more)})
                   ("help" "-h" "--help") (do (print-usage) {:ok true})
                   (do (println "unknown command:" cmd)
                       (print-usage)
                       {:ok false}))
                 (catch Throwable t
                   (println "error:" (str (.getName (class t)) ": " (.getMessage t)))
                   {:ok false}))]
    (shutdown-agents)
    (System/exit (if (:ok result) 0 1))))
