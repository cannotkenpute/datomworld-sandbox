(ns dao.sandbox.code-test
  (:require
    [clojure.set :as set]
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.code :as code]
    [yang.python :as py]
    [yin.vm :as vm]
    [yin.vm.semantic :as sem]))


(defn- eval-ast
  [ast]
  (vm/value (vm/eval (sem/create-vm) ast)))


(deftest compile-source-test
  (testing "compiles to a Yin AST map"
    (let [ast (code/compile-source "1 + 2")]
      (is (map? ast))
      (is (= :application (:type ast)))
      (is (= 3 (eval-ast ast)))))
  (testing "lambda application compiles and evaluates"
    (is (= 15 (eval-ast (code/compile-source "(lambda x: x + 10)(5)")))))
  (testing "ground truth nested lambda application evaluates to 119"
    (is (= 119 (eval-ast
                 (code/compile-source
                   "(lambda f: (lambda g: g(3) + f(4))(lambda y: y * 5))(lambda x: x + 100)")))))
  (testing "compiles identically to yang.python/compile"
    (is (= (py/compile "2 * (3 + 4)")
           (code/compile-source "2 * (3 + 4)")))))


(deftest def->lambda-test
  (testing "def becomes a lambda AST with name and params"
    (let [{:keys [name ast]} (code/def->lambda "def f(x): return x + 1")]
      (is (= 'f name))
      (is (= :lambda (:type ast)))
      (is (= ['x] (:params ast)))
      (is (= :application (get-in ast [:body :type])))))
  (testing "multiple params are preserved in order"
    (let [{:keys [name ast]} (code/def->lambda "def add(a, b): return a + b")]
      (is (= 'add name))
      (is (= ['a 'b] (:params ast)))))
  (testing "def lambda binds and runs under a binder lambda"
    (let [{:keys [ast]} (code/def->lambda "def f(x): return x + 10")
          program {:type :application
                   :operator {:type :lambda
                              :params ['f]
                              :body {:type :application
                                     :operator {:type :variable :name 'f}
                                     :operands [{:type :literal :value 5}]}}
                   :operands [ast]}]
      (is (= 15 (eval-ast program)))))
  (testing "non-def source is rejected"
    (is (thrown? clojure.lang.ExceptionInfo (code/def->lambda "1 + 2")))))


(deftest program-ast-test
  (testing "CRITICAL: two defs with a sibling call evaluate to 30"
    (let [ast (code/program-ast
                ["def f(x): return x + 10"
                 "def g(x): return f(x) * 2"]
                "g(5)")]
      (is (= :application (:type ast)))
      (is (= 30 (eval-ast ast)))))
  (testing "a later def can call an earlier def with multiple params"
    (is (= 21 (eval-ast
                (code/program-ast
                  ["def base(a, b): return a * b"
                   "def add_base(a, b, c): return base(a, b) + c"]
                  "add_base(4, 5, 1)")))))
  (testing "three-def chain shares scope"
    (is (= 12 (eval-ast
                (code/program-ast
                  ["def a(x): return x + 1"
                   "def b(x): return a(x) * 2"
                   "def c(x): return b(x) + a(x)"]
                  "c(3)")))))
  (testing "expression-only program"
    (is (= 7 (eval-ast (code/program-ast [] "3 + 4")))))
  (testing "single def program"
    (is (= 121 (eval-ast (code/program-ast ["def sq(x): return x * x"] "sq(11)")))))
  (testing "accepts def->lambda maps as defs"
    (let [d (code/def->lambda "def f(x): return x - 1")]
      (is (= 4 (eval-ast (code/program-ast [d] "f(5)"))))))
  (testing "program-ast is nested lambda applications (binder lambdas)"
    (let [ast (code/program-ast ["def f(x): return x + 10"] "f(5)")]
      (is (= :lambda (get-in ast [:operator :type])))
      (is (= ['f] (get-in ast [:operator :params])))
      (is (= ['x] (get-in ast [:operands 0 :params]))))))


(deftest ast-datoms-test
  (testing "AST becomes [e a v t m] datoms"
    (let [ast (code/compile-source "1 + 2")
          datoms (code/ast-datoms ast)]
      (is (vector? datoms))
      (is (pos? (count datoms)))
      (is (every? (fn [d] (and (vector? d) (= 5 (count d)) (number? (first d)) (keyword? (second d))))
                  datoms))
      (is (some (fn [[_ a v _ _]] (and (= :yin/type a) (= :application v))) datoms))
      (is (some (fn [[_ a v _ _]] (and (= :yin/value a) (= 2 v))) datoms))))
  (testing "matches yin.vm/ast->datoms"
    (let [ast (code/compile-source "(lambda x: x + 1)(2)")]
      (is (= (vm/ast->datoms ast) (code/ast-datoms ast))))))


(deftest ast-hash-test
  (testing "hash format and determinism"
    (let [ast (code/compile-source "1 + 2")
          h (code/ast-hash ast)]
      (is (string? h))
      (is (re-matches #"sha256:[0-9a-f]{64}" h))
      (is (= h (code/ast-hash ast)))
      (is (= h (code/ast-hash (code/compile-source "1 + 2"))))))
  (testing "different ASTs hash differently"
    (is (not= (code/ast-hash (code/compile-source "1 + 2"))
              (code/ast-hash (code/compile-source "1 + 3")))))
  (testing "hash is independent of map key order"
    (is (= (code/ast-hash {:type :literal :value 1})
           (code/ast-hash {:value 1 :type :literal})))
    (is (= (code/ast-hash {:type :variable :name 'x})
           (code/ast-hash (array-map :name 'x :type :variable)))))
  (testing "program ASTs hash deterministically"
    (is (= (code/ast-hash (code/program-ast ["def f(x): return x + 10"] "f(5)"))
           (code/ast-hash (code/program-ast ["def f(x): return x + 10"] "f(5)"))))))


(deftest functions-test
  (testing "finds def names and params in a program AST's datoms"
    (let [ast (code/program-ast
                ["def f(x): return x + 10"
                 "def g(x): return f(x) * 2"]
                "g(5)")
          fns (code/functions (code/ast-datoms ast))]
      (is (= 2 (count fns)))
      (is (= ["f" "g"] (mapv :name fns)))
      (is (= [["x"] ["x"]] (mapv :params fns)))
      (is (every? (fn [{:keys [eid]}] (number? eid)) fns))))
  (testing "multi-param functions keep param order"
    (let [fns (code/functions
                (code/ast-datoms
                  (code/program-ast ["def add(a, b): return a + b"] "add(1, 2)")))]
      (is (= [{:name "add" :params ["a" "b"]}] (mapv #(select-keys % [:name :params]) fns)))))
  (testing "also finds defs in ASTs produced by yang.python/compile (Z-wrapped)"
    (let [fns (code/functions (vm/ast->datoms (py/compile "def f(x): return x + 1")))]
      (is (= 1 (count fns)))
      (is (= "f" (:name (first fns))))
      (is (= ["x"] (:params (first fns))))))
  (testing "accepts an AST map directly"
    (is (= ["f"] (mapv :name (code/functions
                               (code/program-ast ["def f(x): return x + 1"] "f(1)"))))))
  (testing "no functions in a bare expression"
    (is (= [] (code/functions (code/ast-datoms (code/compile-source "1 + 2")))))))


(deftest find-references-test
  (testing "finds variable nodes naming the symbol"
    (let [ast (code/program-ast
                ["def f(x): return x + 10"
                 "def g(x): return f(x) * 2"]
                "g(5)")
          datoms (code/ast-datoms ast)
          refs-f (code/find-references datoms "f")
          refs-g (code/find-references datoms "g")]
      ;; f appears once in g's body plus once in the final expr? final expr calls g;
      ;; g is referenced in g(5); f is referenced once inside g's body.
      (is (seq refs-f))
      (is (seq refs-g))
      (is (every? (fn [{:keys [eid type]}] (and (number? eid) (= :variable type))) refs-f))
      (is (every? (fn [{:keys [eid type]}] (and (number? eid) (= :variable type))) refs-g))
      ;; every reported eid is a real variable node named f
      (is (every? (fn [{:keys [eid]}]
                    (some (fn [[e a v _ _]] (and (= e eid) (= a :yin/name) (= v 'f))) datoms))
                  refs-f))
      ;; the binder lambda param is not reported
      (let [ref-eids (set (map :eid refs-f))
            lambda-param-eids (set (for [[e a v _ _] datoms
                                         :when (and (= a :yin/params) (= v ['f]))]
                                     e))]
        (is (empty? (set/intersection ref-eids lambda-param-eids))))))
  (testing "accepts a symbol and returns [] when absent"
    (let [datoms (code/ast-datoms (code/compile-source "x + 1"))]
      (is (= (code/find-references datoms "x")
             (code/find-references datoms 'x)))
      (is (seq (code/find-references datoms "x")))
      (is (= [] (code/find-references datoms "nope"))))))


(deftest round-trip-test
  (testing "compile-source AST round-trips through datoms"
    (let [ast (code/compile-source "(lambda x: x + 10)(5)")]
      (is (= ast (code/round-trip ast)))
      (is (= 15 (eval-ast (code/round-trip ast))))))
  (testing "program AST round-trips and still evaluates to 30"
    (let [ast (code/program-ast
                ["def f(x): return x + 10"
                 "def g(x): return f(x) * 2"]
                "g(5)")
          rt (code/round-trip ast)]
      (is (= ast rt))
      (is (= 30 (eval-ast rt)))))
  (testing "round-trip equals datoms->ast of ast-datoms"
    (let [ast (code/program-ast ["def f(x): return x * 3"] "f(4)")]
      (is (= (vm/datoms->ast (code/ast-datoms ast))
             (code/round-trip ast))))))
