(ns dao.sandbox.trace-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.trace :as trace]
    [dao.stream :as ds]
    [yang.python :as py]
    [yin.vm :as vm]
    [yin.vm.semantic :as sem]))


(defn- eval-opts
  "One-arg capture callable: builds a telemetry-enabled semantic VM and evals src."
  [src]
  (fn [opts]
    (vm/value (vm/eval (sem/create-vm opts) (py/compile src)))))


(deftest capture-eval-test
  (let [[result tr] (trace/capture (eval-opts "1 + 2"))]
    (is (= 3 result))
    (is (vector? tr))
    (is (pos? (trace/steps tr)))
    (is (> (count tr) 0))
    (is (= :init (first (map :phase tr))))
    (let [phases (set (map :phase tr))]
      (is (contains? phases :step))
      (is (contains? phases :halt)))
    (is (every? #(= :vm/snapshot (:type %)) tr))
    (is (every? #(pos? (:datoms %)) tr))
    (is (= :sandbox (:vm-id (first tr))))
    (is (= :semantic (:model (first tr))))
    (is (every? #(integer? (:step %)) tr))))


(deftest summary-shape-test
  (let [[_ tr] (trace/capture (eval-opts "1 + 2"))
        s (trace/summary tr)]
    (is (= #{:steps :events} (set (keys s))))
    (is (= (trace/steps tr) (:steps s)))
    (is (pos? (:steps s)))
    (is (= (count (filter #(= :step (:phase %)) tr)) (trace/steps tr)))
    (is (vector? (:events s)))
    (is (= (count tr) (count (:events s))))
    (is (every? map? (:events s)))
    (is (every? #(contains? % :phase) (:events s)))
    (is (= (map :phase tr) (map :phase (:events s))))
    (is (= (map :datoms tr) (map :datoms (:events s))))))


(deftest trace-datoms-shape-test
  (let [[_ tr] (trace/capture (eval-opts "1 + 2"))
        datoms (trace/trace-datoms tr)]
    (is (vector? datoms))
    (is (every? #(and (vector? %) (= 5 (count %))) datoms))
    (is (every? #(instance? Long (nth % 0)) datoms))
    (is (every? #(keyword? (nth % 1)) datoms))
    (is (every? #(zero? (nth % 4)) datoms))
    (let [ts (mapv #(nth % 3) datoms)]
      (is (= ts (vec (sort ts))))
      (is (apply distinct? ts)))
    (let [phase-datoms (filter #(= :trace/phase (nth % 1)) datoms)]
      (is (= (map :phase tr) (mapv #(nth % 2) phase-datoms))))
    (is (some #(and (= :trace/phase (nth % 1)) (= :step (nth % 2))) datoms))
    (is (some #(and (= :trace/phase (nth % 1)) (= :halt (nth % 2))) datoms))
    (is (= (map :e tr) (distinct (map first datoms))))
    (is (every? #{9 10} (vals (frequencies (map first datoms)))))))


(deftest steps-positive-for-tiny-programs-test
  (doseq [[src expected] [["3" 3]
                          ["1 + 2" 3]
                          ["(lambda x: x + 10)(5)" 15]]]
    (testing src
      (let [[result tr] (trace/capture (eval-opts src))]
        (is (= expected result))
        (is (pos? (trace/steps tr)))
        (is (pos? (count (trace/trace-datoms tr))))))))


(deftest capture-thunk-test
  (let [[result tr] (trace/capture (fn [] 42))]
    (is (= 42 result))
    (is (= [] tr))
    (is (zero? (trace/steps tr)))
    (is (= {:steps 0 :events []} (trace/summary tr)))
    (is (= [] (trace/trace-datoms tr)))))


(deftest capture-provides-telemetry-opts-test
  (let [[opts tr] (trace/capture (fn [opts] opts))]
    (is (= :sandbox (get-in opts [:telemetry :vm-id])))
    (is (satisfies? ds/IDaoStreamReader (get-in opts [:telemetry :stream])))
    (is (= [] tr))
    (is (zero? (trace/steps tr))))
  (let [[result tr] (trace/capture
                      (fn [opts]
                        (vm/value (vm/eval (sem/create-vm opts) (py/compile "1 + 2")))))]
    (is (= 3 result))
    (is (pos? (trace/steps tr)))))
