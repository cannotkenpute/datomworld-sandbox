(ns dao.sandbox.engine-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dao.stream :as dao.stream]
            [yang.python :as py]
            [dao.sandbox.engine :as engine]))

(deftest stdout-lives-on-a-dao-stream
  (testing "stdout capture is a dao.stream ringbuffer read with cursors"
    (let [e (engine/eval-source (engine/create) "print(1)")
          s (get-in e [:engine/vm :store :engine/stdout])]
      (is (satisfies? dao.stream/IDaoStreamReader s))
      (is (= ["1"] (vec (dao.stream/->seq nil s))))
      ;; reading is non-destructive: any number of readers see the same lines
      (is (= ["1"] (vec (dao.stream/->seq nil s))))
      (is (= (engine/output e) (vec (dao.stream/->seq nil s)))))))

(deftest fresh-engine
  (testing "a new engine is empty and exposes the contract accessors"
    (let [e (engine/create)]
      (is (= :empty (engine/status e)))
      (is (nil? (engine/value e)))
      (is (nil? (engine/error-message e)))
      (is (= [] (engine/output e)))
      (is (= {} (engine/bindings e)))
      (is (contains? e :engine/vm))
      (is (contains? e :engine/status))
      (is (contains? e :engine/output)))))

(deftest arithmetic-evaluates
  (testing "1 + 2 => 3 via eval-source"
    (let [e (engine/eval-source (engine/create) "1 + 2")]
      (is (= :ok (engine/status e)))
      (is (= 3 (engine/value e)))
      (is (nil? (engine/error-message e))))))

(deftest eval-ast-directly
  (testing "eval-ast accepts a yang.python AST"
    (let [e (engine/eval-ast (engine/create) (py/compile "(lambda x: x * 2)(21)"))]
      (is (= :ok (engine/status e)))
      (is (= 42 (engine/value e))))))

(deftest print-is-captured
  (testing "print(42) is captured and returns nil"
    (let [e (engine/eval-source (engine/create) "print(42)")]
      (is (= :ok (engine/status e)))
      (is (= ["42"] (engine/output e)))
      (is (nil? (engine/value e)))))

  (testing "several prints accumulate, including non-string values"
    (let [e (-> (engine/create)
                (engine/eval-source "print(1)")
                (engine/eval-source "print(2 + 3)")
                (engine/eval-source "print(1, 2)"))]
      (is (= ["1" "5" "1 2"] (engine/output e)))
      (is (= :ok (engine/status e)))))

  (testing "print inside a lambda call is captured"
    (let [e (engine/eval-source (engine/create) "(lambda x: print(x))(7)")]
      (is (= ["7"] (engine/output e)))
      (is (nil? (engine/value e))))))

(deftest bad-source-is-an-error-not-a-throw
  (testing "assignment is not in the Yang subset: compile fails into :error"
    (let [e (engine/eval-source (engine/create) "x = 1")]
      (is (= :error (engine/status e)))
      (is (string? (engine/error-message e)))
      (is (not (str/blank? (engine/error-message e))))
      (is (nil? (engine/value e)))
      (is (= [] (engine/output e)))))

  (testing "unbalanced syntax fails into :error"
    (let [e (engine/eval-source (engine/create) "1 +")]
      (is (= :error (engine/status e)))
      (is (string? (engine/error-message e)))))

  (testing "an unknown variable is a VM exception, caught as :error"
    (let [e (engine/eval-source (engine/create) "undefined_name + 1")]
      (is (= :error (engine/status e)))
      (is (re-find #"Unable to resolve symbol"
                   (engine/error-message e)))
      (is (nil? (engine/value e)))))

  (testing "print before a runtime error is still captured"
    (let [e (engine/eval-source (engine/create)
                                "print(1) + undefined_name")]
      (is (= :error (engine/status e)))
      (is (= ["1"] (engine/output e))))))

(deftest def-via-eval-program
  (testing "two defs plus an expression compose into one AST => 30"
    (let [e (engine/eval-program (engine/create)
                                 ["def f(x): return x + 10"
                                  "def g(x): return f(x) * 2"]
                                 "g(5)")]
      (is (= :ok (engine/status e)))
      (is (= 30 (engine/value e)))
      (is (nil? (engine/error-message e)))))

  (testing "a single def and an expression => 7"
    (let [e (engine/eval-program (engine/create)
                                 ["def f(x): return x + 1"]
                                 "f(6)")]
      (is (= 7 (engine/value e)))))

  (testing "defs with no expression use the value as-is"
    (let [e (engine/eval-program (engine/create)
                                 ["def f(x): return x + 1"]
                                 "f(1) + f(2)")]
      (is (= 5 (engine/value e)))))

  (testing "program print calls are captured"
    (let [e (engine/eval-program (engine/create)
                                 ["def f(x): return x * 2"]
                                 "print(f(21))")]
      (is (= :ok (engine/status e)))
      (is (= ["42"] (engine/output e)))
      (is (nil? (engine/value e)))))

  (testing "a malformed def becomes :error, not a throw"
    (let [e (engine/eval-program (engine/create)
                                 ["def broken("]
                                 "1 + 2")]
      (is (= :error (engine/status e)))
      (is (string? (engine/error-message e)))))

  (testing "an expression error in a program becomes :error"
    (let [e (engine/eval-program (engine/create)
                                 ["def f(x): return x + 1"]
                                 "nope(1)")]
      (is (= :error (engine/status e)))
      (is (re-find #"Unable to resolve symbol" (engine/error-message e))))))

(deftest eval-program-fallback-without-module-6
  (testing "the local nested-lambda fallback also composes defs correctly"
    (with-redefs-fn {(ns-resolve 'dao.sandbox.engine 'code-program-ast)
                     (constantly nil)}
      (fn []
        (let [e (engine/eval-program (engine/create)
                                     ["def f(x): return x + 10"
                                      "def g(x): return f(x) * 2"]
                                     "g(5)")]
          (is (= :ok (engine/status e)))
          (is (= 30 (engine/value e))))))))

(deftest sequential-evals-share-one-engine
  (testing "two evals in a row both work and keep prior output"
    (let [e1 (engine/eval-source (engine/create) "1 + 2")
          e2 (engine/eval-source e1 "3 * 4")
          e3 (engine/eval-source e2 "print(99)")]
      (is (= 3 (engine/value e1)))
      (is (= 12 (engine/value e2)))
      (is (= ["99"] (engine/output e3)))
      (is (= :ok (engine/status e3)))))

  (testing "an error does not poison the engine for the next eval"
    (let [e1 (engine/eval-source (engine/create) "1 + 2")
          e2 (engine/eval-source e1 "x = 1")
          e3 (engine/eval-source e2 "10 - 4")]
      (is (= :error (engine/status e2)))
      (is (= :ok (engine/status e3)))
      (is (= 6 (engine/value e3)))
      (is (nil? (engine/error-message e3)))))

  (testing "an error mid-program leaves earlier output in place"
    (let [e1 (engine/eval-source (engine/create) "print(1)")
          e2 (engine/eval-source e1 "undefined_thing")
          e3 (engine/eval-source e2 "print(2)")]
      (is (= :error (engine/status e2)))
      (is (= ["1"] (engine/output e2)))
      (is (= ["1" "2"] (engine/output e3)))
      (is (= :ok (engine/status e3))))))

(deftest host-bindings
  (testing "bind x 5 makes `x + 1` evaluate to 6"
    (let [e (-> (engine/create)
                (engine/bind 'x 5)
                (engine/eval-source "x + 1"))]
      (is (= :ok (engine/status e)))
      (is (= 6 (engine/value e)))
      (is (= {'x 5} (engine/bindings e)))))

  (testing "bindings survive across evals and can be added to"
    (let [e (-> (engine/create)
                (engine/bind 'x 5)
                (engine/eval-source "x + 1")
                (engine/bind 'y 10)
                (engine/eval-source "x + y"))]
      (is (= 15 (engine/value e)))
      (is (= {'x 5 'y 10} (engine/bindings e)))))

  (testing "a later bind overrides the earlier value"
    (let [e (-> (engine/create)
                (engine/bind 'x 5)
                (engine/bind 'x 7)
                (engine/eval-source "x + 1"))]
      (is (= 8 (engine/value e)))
      (is (= {'x 7} (engine/bindings e)))))

  (testing "string names are coerced to symbols"
    (let [e (-> (engine/create)
                (engine/bind "n" 41)
                (engine/eval-source "n + 1"))]
      (is (= 42 (engine/value e)))
      (is (= {'n 41} (engine/bindings e)))))

  (testing "binding does not change status of a fresh engine"
    (let [e (engine/bind (engine/create) 'x 1)]
      (is (= :empty (engine/status e))))))
