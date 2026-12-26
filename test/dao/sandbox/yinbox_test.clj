(ns dao.sandbox.yinbox-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dao.sandbox.yinbox :as yinbox]))

(deftest identity-shape
  (let [id (yinbox/runtime-identity)]
    (is (= "python3:core" (:runtime id)))
    (is (= "yin.vm" (:engine id)))
    (is (= "yin-python3-v1" (:semantic-abi id)))
    (is (string? (:image-version id)))
    (is (map? (:compatibility id)))))

(deftest eval-runs-supported-subset
  (let [r (yinbox/eval-source "def square(x): return x * x\nprint(square(6))")]
    (is (= "ok" (:status r)))
    (is (= ["36"] (:output r)))))

(deftest eval-returns-scalar-value
  (let [r (yinbox/eval-source "1 + 2")]
    (is (= "ok" (:status r)))
    (is (= 3 (:value r)))))

(deftest eval-reports-unsupported
  (let [r (yinbox/eval-source "[1, 2, 3]")]
    (is (= "error" (:status r)))
    (is (str/includes? (:error r) "unsupported"))))

(deftest supported?-predicate
  (is (true? (yinbox/supported? "1 + 2")))
  (is (false? (yinbox/supported? "x = 5")))
  (is (false? (yinbox/supported? "import math"))))
