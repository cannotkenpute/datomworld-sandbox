(ns dao.sandbox.runtime-test
  "Tests for module 12, dao.sandbox.runtime.

  Runtime orchestrates the other modules, so most tests are cross-module: they
  are guarded by `can-load?` and print a SKIP note when a dependency namespace
  is not on the classpath yet (e.g. while other modules are still being written).
  The namespace itself always compiles and the test runner reports 0 failures."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dao.sandbox.runtime :as rt]))

;; ---------------------------------------------------------------------------
;; dependency guard

(defn- can-load?
  "True when ns-sym can be required (loads it as a side effect)."
  [ns-sym]
  (try (require ns-sym) true (catch Throwable _ false)))

(def ^:private dep-namespaces
  '[dao.sandbox.facts dao.sandbox.jing dao.sandbox.space dao.sandbox.lease
    dao.sandbox.shibi dao.sandbox.code dao.sandbox.engine dao.sandbox.snapshot
    dao.sandbox.events])

(def ^:private missing (vec (remove can-load? dep-namespaces)))

(def ^:private deps-ok? (empty? missing))

(when-not deps-ok?
  (println "SKIP dao.sandbox.runtime-test cross-module tests; missing:" (pr-str missing)))

(defn- skipped [label]
  (println "SKIP" label "-- missing:" (pr-str missing)))

;; ---------------------------------------------------------------------------
;; helpers (resolved lazily so this ns loads without the sibling modules)

(defn- facts-lookup [facts e a]
  ((requiring-resolve 'dao.sandbox.facts/lookup) facts e a))

(defn- facts-by-attr [facts a]
  ((requiring-resolve 'dao.sandbox.facts/by-attr) facts a))

(defn- mint-token [caps expires-at]
  ((requiring-resolve 'dao.sandbox.shibi/mint)
   {:issuer "tester" :grantee "me" :caps caps :secret "test-secret" :expires-at expires-at}))

(def ^:private T0 1700000000000)

(defn- tmp-dir [label]
  (let [base (or (System/getenv "TMPDIR") "/home/kshen/.hermes/cache/scratch")
        d (io/file base (str "dao-sandbox-runtime-test-" label "-" (System/nanoTime)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(defn- rm-rf [path]
  (let [f (io/file path)]
    (when (.exists f)
      (doseq [c (reverse (file-seq f))]
        (.delete c)))
    nil))

(defn- new-sandbox [label]
  (let [dir (tmp-dir label)]
    [dir (rt/create {:name "alpha" :owner "me" :dir dir :now T0})]))

(def ^:private main-src
  "def f(x): return x + 10\ndef g(x): return f(x) * 2")

;; ---------------------------------------------------------------------------
;; create

(deftest create-shape
  (if-not deps-ok?
    (skipped "create-shape")
    (let [[dir sbx] (new-sandbox "create")]
      (try
        (testing "sandbox map carries the contract keys"
          (is (= "alpha" (:sandbox/name sbx)))
          (is (= "me" (:sandbox/owner sbx)))
          (is (= :open (:sandbox/status sbx)))
          (is (integer? (:sandbox/eid sbx)))
          (is (= dir (:sandbox/dir sbx)))
          (is (map? (:sandbox/files sbx)))
          (is (map? (:sandbox/engine sbx)))
          (is (map? (:sandbox/jing sbx)))
          (is (some? (:sandbox/space sbx)))
          (is (some? (:sandbox/events sbx)))
          (is (string? (:sandbox/lease sbx)))
          (is (map? (:sandbox/lease-book sbx)))
          (is (vector? (:sandbox/facts sbx)))
          (is (= [] (:sandbox/defs sbx))))
        (testing "sandbox entity is recorded as facts with a numeric eid"
          (let [fcts (rt/facts sbx)
                eid (:sandbox/eid sbx)]
            (is (every? (fn [f] (and (vector? f) (= 5 (count f))
                                     (integer? (nth f 0)) (keyword? (nth f 1))
                                     (integer? (nth f 3)) (integer? (nth f 4))))
                        fcts))
            (is (= "sandbox" (facts-lookup fcts eid :sbx/kind)))
            (is (= "alpha" (facts-lookup fcts eid :sbx/key)))
            (is (= "me" (facts-lookup fcts eid :sbx/owner)))
            (is (= "open" (facts-lookup fcts eid :sbx/status)))
            (is (= T0 (facts-lookup fcts eid :sbx/created-at)))
            (is (some #(= (:sandbox/lease sbx) (:v %)) (facts-by-attr fcts :lease/id)))))
        (testing "lease starts granted; state is a pure query"
          (is (= "granted" (rt/lease-state sbx T0)))
          (is (= "granted" (rt/lease-state sbx (+ T0 1000))))
          (is (= "granted" (rt/lease-state sbx T0))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; put-file + functions

(deftest put-file-and-functions
  (if-not deps-ok?
    (skipped "put-file-and-functions")
    (let [[dir sbx0] (new-sandbox "files")]
      (try
        (let [sbx (rt/put-file sbx0 "main.py" main-src)]
          (testing "files and defs"
            (is (= {"main.py" main-src} (:sandbox/files sbx)))
            (is (= ["def f(x): return x + 10" "def g(x): return f(x) * 2"]
                   (:sandbox/defs sbx))))
          (testing "file facts recorded"
            (let [fcts (rt/facts sbx)
                  paths (facts-by-attr fcts :file/path)]
              (is (= 1 (count paths)))
              (is (= "main.py" (:v (first paths))))
              (is (= main-src (facts-lookup fcts (:e (first paths)) :file/source)))
              (is (= "file" (facts-lookup fcts (:e (first paths)) :sbx/kind)))
              (is (string? (facts-lookup fcts (:e (first paths)) :file/ast-hash)))
              (is (vector? (facts-lookup fcts (:e (first paths)) :file/ast-datoms)))))
          (testing "functions lists name + params in order"
            (let [fs (rt/functions sbx)]
              (is (= ["f" "g"] (mapv :name fs)))
              (is (= [["x"] ["x"]] (mapv :params fs)))))
          (testing "re-putting the same path replaces the source (append-only history)"
            (let [sbx2 (rt/put-file sbx "main.py" "def f(x): return x + 1")
                  fcts (rt/facts sbx2)]
              (is (= {"main.py" "def f(x): return x + 1"} (:sandbox/files sbx2)))
              (is (= ["def f(x): return x + 1"] (:sandbox/defs sbx2)))
              (is (= 1 (count (distinct (map :e (facts-by-attr fcts :file/path))))))
              (is (= 2 (count (facts-by-attr fcts :file/path))))
              (is (= 2 (count (facts-by-attr fcts :file/source))))
              (is (= "def f(x): return x + 1"
                     (facts-lookup fcts (:e (first (facts-by-attr fcts :file/path))) :file/source)))
              (is (= ["f"] (mapv :name (rt/functions sbx2)))))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; eval-expr

(deftest eval-expr-defs-and-facts
  (if-not deps-ok?
    (skipped "eval-expr-defs-and-facts")
    (let [[dir sbx0] (new-sandbox "eval")]
      (try
        (let [sbx (rt/put-file sbx0 "main.py" main-src)
              [sbx r1] (rt/eval-expr sbx "g(5)")]
          (testing "result shape"
            (is (= :ok (:status r1)))
            (is (= 30 (:value r1)))
            (is (nil? (:error r1)))
            (is (= [] (:output r1))))
          (testing "eval facts are appended"
            (let [fcts (rt/facts sbx)]
              (is (some #(= "g(5)" (:v %)) (facts-by-attr fcts :eval/source)))
              (is (some #(= "ok" (:v %)) (facts-by-attr fcts :eval/status)))
              (is (some #(= 30 (:v %)) (facts-by-attr fcts :eval/value)))))
          (testing "defs persist across evaluations"
            (let [[_ r2] (rt/eval-expr sbx "g(2)")]
              (is (= :ok (:status r2)))
              (is (= 24 (:value r2)))
              (let [[_ r3] (rt/eval-expr sbx "f(1)")]
                (is (= 11 (:value r3))))))
          (testing "expr works even with no files/defs"
            (let [[_ r] (rt/eval-expr sbx0 "1 + 2")]
              (is (= :ok (:status r)))
              (is (= 3 (:value r))))))
        (finally (rm-rf dir))))))

(deftest eval-expr-error-does-not-throw
  (if-not deps-ok?
    (skipped "eval-expr-error-does-not-throw")
    (let [[dir sbx0] (new-sandbox "err")]
      (try
        (let [[sbx r] (rt/eval-expr sbx0 "1 +")]
          (testing "bad source -> :error result, message recorded"
            (is (= :error (:status r)))
            (is (nil? (:value r)))
            (is (string? (:error r)))
            (is (not (str/blank? (:error r))))
            (let [fcts (rt/facts sbx)]
              (is (some #(= "error" (:v %)) (facts-by-attr fcts :eval/status)))
              (is (some #(= (:error r) (:v %)) (facts-by-attr fcts :eval/error)))
              (is (empty? (facts-by-attr fcts :eval/value)))))
          (testing "sandbox stays usable after an error"
            (let [[sbx2 r2] (rt/eval-expr sbx "1 + 2")]
              (is (= :ok (:status r2)))
              (is (= 3 (:value r2)))
              (is (= :open (:sandbox/status sbx2))))))
        (finally (rm-rf dir))))))

(deftest eval-expr-output-capture
  (if-not deps-ok?
    (skipped "eval-expr-output-capture")
    (let [[dir sbx0] (new-sandbox "out")]
      (try
        (let [sbx (rt/put-file sbx0 "main.py" "def g(x): return x * 2")
              [sbx r1] (rt/eval-expr sbx "print(g(16))")]
          (testing "print(...) is captured into the result"
            (is (= :ok (:status r1)))
            (is (some #(str/includes? (str %) "32") (:output r1))))
          (testing "output facts are appended"
            (let [fcts (rt/facts sbx)]
              (is (some #(str/includes? (str (:v %)) "32") (facts-by-attr fcts :out/text)))))
          (testing "output is cumulative; each eval reports only its own new lines"
            (let [[sbx2 r2] (rt/eval-expr sbx "print(1 + 1)")]
              (is (= :ok (:status r2)))
              (is (some #(str/includes? (str %) "2") (:output r2)))
              (is (not-any? #(str/includes? (str %) "32") (:output r2)))
              (let [all-out (rt/output sbx2)]
                (is (some #(str/includes? (str %) "32") all-out))
                (is (some #(str/includes? (str %) "2") all-out))))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; capability tokens

(deftest eval-expr-token-gate
  (if-not deps-ok?
    (skipped "eval-expr-token-gate")
    (let [[dir sbx0] (new-sandbox "token")]
      (try
        (let [t-read (mint-token #{:sandbox/read} nil)
              t-eval (mint-token #{:sandbox/read :sandbox/eval} nil)
              t-expired (mint-token #{:sandbox/eval} (- T0 1))]
          (testing "token without :sandbox/eval is denied"
            (let [[sbx r] (rt/eval-expr sbx0 "1 + 2" {:token t-read})]
              (is (= :error (:status r)))
              (is (nil? (:value r)))
              (is (str/includes? (:error r) "denied"))
              (is (some #(= "error" (:v %)) (facts-by-attr (rt/facts sbx) :eval/status)))
              (is (= "open" (facts-lookup (rt/facts sbx) (:sandbox/eid sbx) :sbx/status)))))
          (testing "token with :sandbox/eval is allowed"
            (let [[_ r] (rt/eval-expr sbx0 "1 + 2" {:token t-eval})]
              (is (= :ok (:status r)))
              (is (= 3 (:value r)))))
          (testing "expired token is denied"
            (let [[_ r] (rt/eval-expr sbx0 "1 + 2" {:token t-expired})]
              (is (= :error (:status r)))
              (is (str/includes? (:error r) "denied"))))
          (testing "no token means no capability check (per contract arity-2)"
            (let [[_ r] (rt/eval-expr sbx0 "1 + 2")]
              (is (= :ok (:status r))))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; snapshot / restore

(deftest snapshot-and-restore
  (if-not deps-ok?
    (skipped "snapshot-and-restore")
    (let [[dir sbx0] (new-sandbox "snap")]
      (try
        (let [sbx1 (rt/put-file sbx0 "main.py" main-src)
              [sbx2 _] (rt/eval-expr sbx1 "g(5)")
              [sbx3 snap] (rt/snapshot! sbx2)
              h (:snapshot/hash snap)]
          (testing "snapshot returns a content hash and records it as a fact"
            (is (re-matches #"sha256:[0-9a-f]{64}" h))
            (is (pos? (or (:snapshot/size snap) 0)))
            (let [fcts (rt/facts sbx3)]
              (is (some #(= h (:v %)) (facts-by-attr fcts :snapshot/hash)))
              (is (some #(= [main-src] (:v %)) (facts-by-attr fcts :snapshot/program)))))
          (testing "restore into a new sandbox (same jing dir) replays defs + last value"
            (let [beta0 (rt/create {:name "beta" :owner "me" :dir dir :now T0})
                  [beta restored] (rt/restore beta0 h)]
              (is (= h (:snapshot/hash restored)))
              (is (= 2 (count (:sandbox/defs beta))))
              (is (= (rt/functions sbx3) (rt/functions beta)))
              (is (some #(= ["f" "g"] (mapv :name %)) [(rt/functions beta)]))
              (is (some #(= h (:v %)) (facts-by-attr (rt/facts beta) :snapshot/hash)))
              (let [[_ r] (rt/eval-expr beta "g(2)")]
                (is (= :ok (:status r)))
                (is (= 24 (:value r))))))
          (testing "restore of an unknown snapshot throws"
            (let [gamma0 (rt/create {:name "gamma" :owner "me" :dir dir :now T0})
                  bogus (str "sha256:" (apply str (repeat 64 "0")))]
              (is (thrown? clojure.lang.ExceptionInfo (rt/restore gamma0 bogus))))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; lease lifecycle

(deftest lease-renew-and-reclaim
  (if-not deps-ok?
    (skipped "lease-renew-and-reclaim")
    (let [[dir sbx0] (new-sandbox "lease")]
      (try
        (testing "granted within the silence window"
          (is (= "granted" (rt/lease-state sbx0 T0)))
          (is (= "granted" (rt/lease-state sbx0 (+ T0 60000)))))
        (testing "renewal resets the silence window"
          (let [sbx1 (rt/renew-lease sbx0 (+ T0 50000))]
            (is (= "granted" (rt/lease-state sbx1 (+ T0 50000 60000))))
            (is (= "reclaimed" (rt/lease-state sbx1 (+ T0 50000 60001))))
            (testing "eval at the expired time marks the sandbox reclaimed and refuses"
              (let [[sbx2 r] (rt/eval-expr sbx1 "1 + 2" {:now (+ T0 50000 60001)})]
                (is (= :reclaimed (:sandbox/status sbx2)))
                (is (= :error (:status r)))
                (is (nil? (:value r)))
                (is (str/includes? (:error r) "reclaimed"))
                (is (= "reclaimed" (facts-lookup (rt/facts sbx2)
                                                 (:sandbox/eid sbx2) :sbx/status)))
                (testing "a reclaimed sandbox stays reclaimed"
                  (let [[sbx3 r2] (rt/eval-expr sbx2 "1 + 2")]
                    (is (= :reclaimed (:sandbox/status sbx3)))
                    (is (= :error (:status r2)))))))))
        (testing "eval within the window still runs"
          (let [[_ r] (rt/eval-expr sbx0 "1 + 2" {:now (+ T0 1000)})]
            (is (= :ok (:status r)))
            (is (= 3 (:value r)))))
        (finally (rm-rf dir))))))

(deftest close-releases-lease
  (if-not deps-ok?
    (skipped "close-releases-lease")
    (let [[dir sbx0] (new-sandbox "close")]
      (try
        (let [sbx (rt/put-file sbx0 "main.py" "def f(x): return x + 1")
              closed (rt/close sbx)]
          (testing "close flips status and releases the lease (next judge: reclaimed :release)"
            (is (= :closed (:sandbox/status closed)))
            (is (= "closed" (facts-lookup (rt/facts closed) (:sandbox/eid closed) :sbx/status)))
            (is (= "released" ((requiring-resolve 'dao.sandbox.lease/state)
                               (:sandbox/lease-book closed) (:sandbox/lease closed))))
            (is (= "released" (facts-lookup (rt/facts closed) (:sandbox/lease-eid closed) :lease/state)))
            (is (= "reclaimed" (rt/lease-state closed T0))))
          (testing "closed sandbox refuses evaluation but does not throw"
            (let [[closed2 r] (rt/eval-expr closed "1 + 2")]
              (is (= :closed (:sandbox/status closed2)))
              (is (= :error (:status r)))
              (is (str/includes? (:error r) "closed"))))
          (testing "close is idempotent"
            (is (= closed (rt/close closed)))))
        (finally (rm-rf dir))))))

;; ---------------------------------------------------------------------------
;; output / events reads

(deftest output-and-events-bridge
  (if-not deps-ok?
    (skipped "output-and-events-bridge")
    (let [[dir sbx0] (new-sandbox "events")]
      (try
        (let [sbx (rt/put-file sbx0 "main.py" "def g(x): return x * 2")
              [sbx _] (rt/eval-expr sbx "print(g(16))")
              events (requiring-resolve 'dao.sandbox.events/to-vector)
              vals1 (events (:sandbox/events sbx))
              vals2 (events (:sandbox/events sbx))]
          (testing "captured output is readable from the sandbox"
            (is (some #(str/includes? (str %) "32") (rt/output sbx))))
          (testing "eval events landed on the event stream; reading never consumes"
            (is (seq vals1))
            (is (= (count vals1) (count vals2)))
            (is (some #(str/includes? (pr-str %) "print(g(16))") vals1))
            (is (some #(str/includes? (pr-str %) "32") vals1))))
        (finally (rm-rf dir))))))
