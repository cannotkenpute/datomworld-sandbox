(ns dao.sandbox.smoke-test
  (:require [clojure.test :refer [deftest is testing]]
            [yang.python :as py]
            [yin.vm :as vm]
            [yin.vm.semantic :as sem]))

(deftest python-runs-on-yin
  (testing "yang.python compiles and yin.vm.semantic evaluates"
    (is (= 3 (vm/value (vm/eval (sem/create-vm) (py/compile "1 + 2")))))
    (is (= 15 (vm/value (vm/eval (sem/create-vm)
                                 (py/compile "(lambda f: f(5))(lambda x: x + 10)")))))))
