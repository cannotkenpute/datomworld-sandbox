(ns dao.sandbox.isolation-test
  "Tests for process-isolated evaluation (dao.sandbox.isolation + dao.sandbox.worker).

  Each test spawns real child JVMs (java -Xmx192m ... clojure.main -m
  dao.sandbox.worker), so the suite takes a few seconds per spawn. A shared
  worker (started once) covers the pure eval cases; timeout, stop! and the
  two-worker isolation test use their own workers so they cannot interfere."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dao.sandbox.isolation :as iso]))

;; ---------------------------------------------------------------------------
;; helpers

(defn- tmp-dir [label]
  (let [base (or (System/getenv "TMPDIR") "/home/kshen/.hermes/cache/scratch")
        d (io/file base (str "dao-sandbox-isolation-test-" label "-" (System/nanoTime)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(defn- rm-rf [path]
  (let [f (io/file path)]
    (when (.exists f)
      (doseq [c (reverse (file-seq f))]
        (.delete c)))
    nil))

(defn- start-worker [label & {:as opts}]
  (let [dir (tmp-dir label)]
    (assoc (iso/start (merge {:name label :dir dir :memory-mb 192 :timeout-ms 8000} opts))
           :test-dir dir)))

;; ---------------------------------------------------------------------------
;; shared worker for the pure eval cases

(def ^:private shared (atom nil))

(defn- shared-worker []
  (or @shared
      (reset! shared (start-worker "shared"))))

(use-fixtures :once
  (fn [once]
    (try
      (once)
      (finally
        (when-let [w @shared]
          (iso/stop! w)
          (rm-rf (:test-dir w)))))))

;; ---------------------------------------------------------------------------
;; start / info / basic eval

(deftest start-shape
  (let [w (start-worker "shape" :timeout-ms 4321)]
    (try
      (testing "a real child JVM process is running"
        (is (iso/alive? w))
        (let [i (iso/info w)]
          (is (= :process (:mode i)))
          (is (integer? (:pid i)))
          (is (pos? (:pid i)))
          (is (= 192 (:memory-mb i)))
          (is (= 4321 (:timeout-ms i)))
          (is (= 0 (:restarts i)))))
      (testing "defaults applied when only :name/:dir given"
        (let [dir (tmp-dir "defaults")
              w2 (iso/start {:name "defaults" :dir dir})]
          (try
            (let [i (iso/info w2)]
              (is (= :process (:mode i)))
              (is (= 192 (:memory-mb i)))
              (is (= 3000 (:timeout-ms i))))
            (finally (iso/stop! w2) (rm-rf dir)))))
      (finally
        (iso/stop! w)
        (rm-rf (:test-dir w))))))

(deftest eval-two-plus-two
  (let [r (iso/eval! (shared-worker) {:defs [] :expr "2 + 2"})]
    (is (= :ok (:status r)))
    (is (= 4 (:value r)))
    (is (nil? (:error r)))
    (is (= [] (:output r)))
    (is (false? (:timeout r)))
    (is (number? (:ms r)))
    (is (>= (:ms r) 0))))

(deftest print-capture
  (let [w (shared-worker)]
    (testing "print output is captured, not written to stdout"
      (let [r (iso/eval! w {:defs [] :expr "print(2 * 3)"})]
        (is (= :ok (:status r)))
        (is (= ["6"] (:output r)))
        (is (nil? (:value r)))))
    (testing "output is per-eval (not cumulative)"
      (let [r1 (iso/eval! w {:defs [] :expr "print(11)"})
            r2 (iso/eval! w {:defs [] :expr "print(22)"})]
        (is (= ["11"] (:output r1)))
        (is (= ["22"] (:output r2)))))
    (testing "multiple prints in one eval keep order"
      (let [r (iso/eval! w {:defs ["def g(x): return x + 1"]
                            :expr "print(g(1))"})]
        (is (= :ok (:status r)))
        (is (= ["2"] (:output r)))))))

(deftest def-and-call
  (let [w (shared-worker)]
    (testing "defs are compiled in for the expression"
      (let [r (iso/eval! w {:defs ["def square(x): return x * x"]
                            :expr "square(7)"})]
        (is (= :ok (:status r)))
        (is (= 49 (:value r)))))
    (testing "multiple defs compose"
      (let [r (iso/eval! w {:defs ["def f(x): return x + 10"
                                   "def g(x): return f(x) * 2"]
                            :expr "g(5)"})]
        (is (= :ok (:status r)))
        (is (= 30 (:value r)))))
    (testing "defs from an earlier eval do not leak into a later one"
      (let [r (iso/eval! w {:defs [] :expr "square(2)"})]
        (is (= :error (:status r)))
        (is (string? (:error r)))
        (is (re-find #"Unable to resolve symbol" (:error r)))))))

(deftest errors-are-reported-not-thrown
  (let [w (shared-worker)]
    (testing "unresolved symbol"
      (let [r (iso/eval! w {:defs [] :expr "nope(1)"})]
        (is (= :error (:status r)))
        (is (string? (:error r)))
        (is (false? (:timeout r)))))
    (testing "syntax error"
      (let [r (iso/eval! w {:defs [] :expr "1 +"})]
        (is (= :error (:status r)))
        (is (string? (:error r)))
        (is (false? (:timeout r)))))
    (testing "worker still works after errors"
      (is (= 5 (:value (iso/eval! w {:defs [] :expr "2 + 3"})))))))

(deftest closure-values-are-sanitized
  (let [w (shared-worker)]
    (let [r (iso/eval! w {:defs [] :expr "lambda x: x + 1"})]
      (is (= :ok (:status r)))
      (is (= {:type "closure" :params ["x"]} (:value r)))
      (testing "only type/params cross the boundary (no body/env)"
        (is (not (contains? (:value r) :body)))
        (is (not (contains? (:value r) :env)))
        (is (= 2 (count (:value r)))))
      (testing "value is valid EDN round-trippable"
        (is (= {:type "closure" :params ["x"]}
               (edn/read-string (pr-str (:value r)))))))
    (testing "multi-param closure"
      (let [r (iso/eval! w {:defs [] :expr "lambda a, b: a + b"})]
        (is (= :ok (:status r)))
        (is (= {:type "closure" :params ["a" "b"]} (:value r)))))))

;; ---------------------------------------------------------------------------
;; timeout

(deftest timeout-kills-child-and-respawns
  (let [w (start-worker "timeout" :timeout-ms 8000)]
    (try
      (let [r0 (iso/eval! w {:defs [] :expr "1 + 1"})
            pid0 (:pid (iso/info w))]
        (is (= 2 (:value r0)))
        (is (iso/alive? w))
        (is (integer? pid0))
        (testing "self-applying lambda loops forever in the VM -> timeout"
          (let [r (iso/eval! w {:defs []
                                :expr "(lambda f: f(f))(lambda f: f(f))"
                                :timeout-ms 400})]
            (is (= :error (:status r)))
            (is (true? (:timeout r)))
            (is (= "timeout after 400 ms" (:error r)))
            (is (vector? (:output r)))
            (is (number? (:ms r)))))
        (testing "child was forcibly destroyed and restarts incremented"
          (is (not (iso/alive? w)))
          (is (nil? (:pid (iso/info w))))
          (is (= 1 (:restarts (iso/info w)))))
        (testing "next eval respawns lazily and works"
          (let [r2 (iso/eval! w {:defs [] :expr "3 * 3"})]
            (is (= :ok (:status r2)))
            (is (= 9 (:value r2)))
            (is (false? (:timeout r2))))
          (is (iso/alive? w))
          (is (integer? (:pid (iso/info w))))
          (is (= 1 (:restarts (iso/info w)))))
        (testing "defs and output work on the respawned worker"
          (let [r3 (iso/eval! w {:defs ["def h(x): return x * 2"] :expr "h(21)"})]
            (is (= 42 (:value r3))))
          (let [r4 (iso/eval! w {:defs [] :expr "print(7)"})]
            (is (= ["7"] (:output r4))))))
      (finally
        (iso/stop! w)
        (rm-rf (:test-dir w))))))

;; ---------------------------------------------------------------------------
;; stop! / alive?

(deftest stop-and-alive
  (let [w (start-worker "stop")]
    (try
      (is (iso/alive? w))
      (is (integer? (:pid (iso/info w))))
      (is (= 4 (:value (iso/eval! w {:defs [] :expr "2 + 2"}))))
      (iso/stop! w)
      (is (not (iso/alive? w)))
      (is (nil? (:pid (iso/info w))))
      (testing "stop! is idempotent"
        (iso/stop! w)
        (is (not (iso/alive? w))))
      (testing "info after stop keeps mode/limits/restarts"
        (let [i (iso/info w)]
          (is (= :process (:mode i)))
          (is (= 192 (:memory-mb i)))
          (is (= 0 (:restarts i)))))
      (finally
        (iso/stop! w)
        (rm-rf (:test-dir w))))))

;; ---------------------------------------------------------------------------
;; two workers

(deftest two-workers-are-independent
  (let [w1 (start-worker "iso-a")
        w2 (start-worker "iso-b")]
    (try
      (is (iso/alive? w1))
      (is (iso/alive? w2))
      (is (not= (:pid (iso/info w1)) (:pid (iso/info w2))))
      (testing "separate engine state: defs in w1 are unknown to w2"
        (let [r1 (iso/eval! w1 {:defs ["def f(x): return x + 1"] :expr "f(1)"})
              r2 (iso/eval! w2 {:defs [] :expr "f(1)"})]
          (is (= :ok (:status r1)))
          (is (= 2 (:value r1)))
          (is (= :error (:status r2)))
          (is (re-find #"Unable to resolve symbol" (:error r2)))))
      (testing "output streams are separate"
        (is (= ["111"] (:output (iso/eval! w1 {:defs [] :expr "print(111)"}))))
        (is (= ["222"] (:output (iso/eval! w2 {:defs [] :expr "print(222)"}))))
        (is (= ["333"] (:output (iso/eval! w1 {:defs [] :expr "print(333)"})))))
      (testing "stopping one leaves the other alive"
        (iso/stop! w1)
        (is (not (iso/alive? w1)))
        (is (iso/alive? w2))
        (is (= 10 (:value (iso/eval! w2 {:defs [] :expr "10 + 0"})))))
      (finally
        (iso/stop! w1)
        (iso/stop! w2)
        (rm-rf (:test-dir w1))
        (rm-rf (:test-dir w2))))))
