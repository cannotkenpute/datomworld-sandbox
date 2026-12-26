(ns dao.sandbox.pyfront-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.engine :as engine]
    [dao.sandbox.pyfront :as pyfront]))


(defn- compile-error
  "Run compile-script expecting an ex-info; returns its ex-data plus :message,
  or nil when compile-script did not throw ex-info."
  [src]
  (try
    (pyfront/compile-script src)
    nil
    (catch clojure.lang.ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(defn- ok
  "Run `src` on a fresh engine, assert it evaluated cleanly, return the engine."
  [src]
  (let [e (pyfront/run-script (engine/create) src)]
    (is (= :ok (engine/status e))
        (str "expected :ok but got " (pr-str (engine/status e))
             " / " (pr-str (engine/error-message e))))
    e))


;; ============================================================================
;; compile-script: shape of the result
;; ============================================================================

(deftest compile-script-shape
  (testing "empty and comment-only scripts => defs [] and expr \"None\""
    (is (= {:defs [] :expr "None"} (pyfront/compile-script "")))
    (is (= {:defs [] :expr "None"} (pyfront/compile-script "\n   \n# just a comment\n\n")))
    (is (= {:defs [] :expr "None"} (pyfront/compile-script nil))))

  (testing "compile-script returns a vector of def strings and one expr string"
    (let [r (pyfront/compile-script "def f(x): return x + 1\nf(2)")]
      (is (vector? (:defs r)))
      (is (string? (:expr r)))
      (is (= ["def f(x): return x + 1"] (:defs r)))
      (is (= "f(2)" (:expr r)))))

  (testing "defs are collected in source order; the last expression is the expr"
    (let [{:keys [defs expr]} (pyfront/compile-script
                               "def f(x): return x + 1\ndef g(x): return f(x) * 2\ng(3)")]
      (is (= ["def f(x): return x + 1" "def g(x): return f(x) * 2"] defs))
      (is (= "g(3)" expr))))

  (testing "a def-only script has the literal expr \"None\""
    (is (= "None" (:expr (pyfront/compile-script "def f(x): return x + 1")))))

  (testing "a script ending in an assignment still runs it and evaluates to None"
    (is (= "(lambda x: (None))(1)" (:expr (pyfront/compile-script "x = 1"))))
    (is (nil? (engine/value (ok "x = 1"))))))

(deftest compile-script-desugaring-strings
  (testing "assignment chain desugars to the nested-lambda pattern from §0"
    ;; x = 1 / y = x + 2 / print(x * y)
    (is (= {:defs []
            :expr "(lambda x: ((lambda y: (print(x * y)))(x + 2)))(1)"}
           (pyfront/compile-script "x = 1\ny = x + 2\nprint(x * y)"))))

  (testing "augmented assignment desugars to (lambda x: rest)(x + (rhs))"
    (is (= {:defs []
            :expr "(lambda x: ((lambda x: (x))(x + (3))))(5)"}
           (pyfront/compile-script "x = 5\nx += 3\nx"))))

  (testing "a preceding expression statement is sequenced with (lambda _: ...)"
    (is (= {:defs []
            :expr "(lambda _: (x + 1))(print(0))"}
           (pyfront/compile-script "print(0)\nx + 1")))))


;; ============================================================================
;; assignment sequencing
;; ============================================================================

(deftest assignment-sequencing
  (testing "x = 1; y = x + 2; x * y => 3"
    (let [e (ok "x = 1\ny = x + 2\nx * y")]
      (is (= 3 (engine/value e)))
      (is (nil? (engine/error-message e)))))

  (testing "later assignments see earlier ones and shadow them"
    (let [e (ok "x = 1\nx = x + 10\nx = x * 2\nx")]
      (is (= 22 (engine/value e)))))

  (testing "assignment RHS may call an expression built from several variables"
    (let [e (ok "a = 2\nb = 3\nc = a * b + 1\nc")]
      (is (= 7 (engine/value e)))))

  (testing "the chain evaluates assignments left to right"
    (let [e (ok "a = 1\nb = a + 1\nc = b + 1\nd = c + 1\na + b + c + d")]
      (is (= 10 (engine/value e)))))

  (testing "a script ending in an assignment still runs it and yields nil"
    (let [e (ok "print(1)\nx = 5")]
      (is (= ["1"] (engine/output e)))
      (is (nil? (engine/value e))))))


;; ============================================================================
;; augmented assignment
;; ============================================================================

(deftest augmented-assignment
  (testing "x += 3"
    (let [e (ok "x = 5\nx += 3\nx")]
      (is (= 8 (engine/value e)))))

  (testing "-= and *="
    (let [e (ok "x = 10\nx -= 4\nx *= 2\nx")]
      (is (= 12 (engine/value e)))))

  (testing "+= with a compound RHS is parenthesised: x += 1 + 2"
    (let [e (ok "x = 1\nx += 1 + 2\nx")]
      (is (= 4 (engine/value e)))))

  (testing "augmented assignment works without spaces (x+=4) and with /=" 
    (let [e (ok "x = 1\nx+=4\nx")]
      (is (= 5 (engine/value e))))
    (let [e (ok "x = 9\nx /= 2\nx")]
      (is (= 9/2 (engine/value e)))))

  (testing "augmented assignment on a def result"
    (let [e (ok "def two(x): return x * 2\ny = two(3)\ny += 1\ny")]
      (is (= 7 (engine/value e))))))


;; ============================================================================
;; print capture
;; ============================================================================

(deftest print-capture
  (testing "the verified example prints 3 and returns nil"
    (let [e (ok "x = 1\ny = x + 2\nprint(x * y)")]
      (is (= ["3"] (engine/output e)))
      (is (nil? (engine/value e)))))

  (testing "prints from statements accumulate in call order"
    (let [e (ok "print(1)\nx = 2\nprint(x)\nprint(x + 1)\nprint(1, 2)")]
      (is (= ["1" "2" "3" "1 2"] (engine/output e)))))

  (testing "print inside a def is captured when called"
    (let [e (ok "def hi(x): return print(x)\nhi(42)\n7")]
      (is (= ["42"] (engine/output e)))
      (is (= 7 (engine/value e)))))

  (testing "print in an assignment RHS runs as well"
    (let [e (ok "x = print(9)\n7")]
      (is (= ["9"] (engine/output e)))
      (is (= 7 (engine/value e))))))


;; ============================================================================
;; def + assignment + call
;; ============================================================================

(deftest def-assignment-call
  (testing "def, assignment, call, print, and a final expression"
    (let [e (ok "def square(x): return x * x\nn = 6\nprint(square(n))\nsquare(n) + 1")]
      (is (= ["36"] (engine/output e)))
      (is (= 37 (engine/value e)))))

  (testing "an assignment RHS can call a def with a multi-parameter signature"
    (let [e (ok "def add(a, b): return a + b\nn = add(2, 3)\nn * 2")]
      (is (= 10 (engine/value e)))))

  (testing "several defs: a later def can call an earlier one"
    (let [e (ok "def f(x): return x + 10\ndef g(x): return f(x) * 2\ng(5)")]
      (is (= 30 (engine/value e)))))

  (testing "defs interleaved with statements are still collected in order"
    (let [src "def f(x): return x + 1\nx = 2\ndef g(x): return f(x) * 3\ng(x)"]
      (is (= ["def f(x): return x + 1" "def g(x): return f(x) * 3"]
             (:defs (pyfront/compile-script src))))
      (let [e (ok src)]
        (is (= 9 (engine/value e))))))

  (testing "a def with no parameters"
    (let [e (ok "def answer(): return 42\nanswer()")]
      (is (= 42 (engine/value e)))))

  (testing "a def alone evaluates cleanly to nil"
    (let [e (ok "def f(x): return x + 1")]
      (is (nil? (engine/value e))))))


;; ============================================================================
;; last-expression value
;; ============================================================================

(deftest last-expression-value
  (testing "a bare expression is the script value"
    (is (= 3 (engine/value (ok "1 + 2"))))
    (is (= 42 (engine/value (ok "(lambda x: x * 2)(21)")))))

  (testing "the last expression is the value; earlier expression statements are discarded"
    (let [e (ok "1 + 2\n3 + 4\n5 + 6")]
      (is (= 11 (engine/value e)))))

  (testing "only the final print is the value (nil) while all prints are output"
    (let [e (ok "print(1)\nprint(2)\nprint(3)")]
      (is (= ["1" "2" "3"] (engine/output e)))
      (is (nil? (engine/value e)))))

  (testing "comparisons and boolean literals are expressions, not assignments"
    (let [e (ok "x = 2\nx == 2")]
      (is (= true (engine/value e))))
    (is (= true (engine/value (ok "True"))))
    (is (nil? (engine/value (ok "None")))))

  (testing "a ternary last expression"
    (let [e (ok "x = 2\n2 if x == 1 else 3")]
      (is (= 3 (engine/value e))))
    (let [e (ok "x = 1\n2 if x == 1 else 3")]
      (is (= 2 (engine/value e)))))

  (testing "a def-only script yields None"
    (let [e (ok "def f(x): return x + 1")]
      (is (nil? (engine/value e))))))


;; ============================================================================
;; comments and blank lines
;; ============================================================================

(deftest comments-and-blank-lines
  (testing "full-line comments and blank lines are skipped"
    (let [e (ok "# leading comment\n\nx = 2\n   \n# another\ny = x * 3\ny + 1")]
      (is (= 7 (engine/value e)))))

  (testing "indented comments are skipped, not treated as indented code"
    (let [e (ok "x = 4\n   # note\nx")]
      (is (= 4 (engine/value e)))))

  (testing "trailing comments are stripped from defs, assignments and expressions"
    (let [{:keys [defs expr]} (pyfront/compile-script
                               "def f(x): return x + 1  # add one\nx = f(1) # call\nprint(x) # show")]
      (is (= ["def f(x): return x + 1"] defs))
      (is (= "(lambda x: (print(x)))(f(1))" expr)))
    (let [e (ok "def f(x): return x + 1  # add one\nx = f(1) # call\nprint(x) # show")]
      (is (= ["2"] (engine/output e)))))

  (testing "a # inside a string literal is not a comment"
    (let [e (ok "s = \"a#b\"\ns")]
      (is (= "a#b" (engine/value e)))))

  (testing "comments do not shift the reported line number"
    (let [d (compile-error "# c\n\nx = 1\n# c\nfor i in range(3):\n    print(i)")]
      (is (= 5 (:line d)))
      (is (= "for i in range(3):" (:source d))))))


;; ============================================================================
;; error line numbers
;; ============================================================================

(deftest error-line-numbers
  (testing "if block"
    (let [d (compile-error "x = 1\nif x:\n    print(x)")]
      (is (= 2 (:line d)))
      (is (= "if x:" (:source d)))
      (is (re-find #"line 2" (:message d)))
      (is (re-find #"if" (:reason d)))))

  (testing "for loop on a later line keeps counting blank/comment lines"
    (let [d (compile-error "# header\n\nx = 1\nfor i in range(3):\n    print(i)\nx")]
      (is (= 4 (:line d)))
      (is (= "for i in range(3):" (:source d)))))

  (testing "import"
    (let [d (compile-error "import os\nos")]
      (is (= 1 (:line d)))
      (is (= "import os" (:source d)))))

  (testing "multi-line def is rejected at the def line"
    (let [d (compile-error "def f(x):\n    return x + 1\nf(1)")]
      (is (= 1 (:line d)))
      (is (= "def f(x):" (:source d)))
      (is (re-find #"def" (:message d)))))

  (testing "def without a return on the same line"
    (let [d (compile-error "x = 1\ndef f(x): x + 1\nf(1)")]
      (is (= 2 (:line d)))))

  (testing "indented line (a block body) is rejected"
    (let [d (compile-error "x = 1\n  y = 2\nx")]
      (is (= 2 (:line d)))
      (is (= "  y = 2" (:source d)))))

  (testing "list literal"
    (let [d (compile-error "x = 1\ny = [1, 2]\ny")]
      (is (= 2 (:line d)))
      (is (= "y = [1, 2]" (:source d)))))

  (testing "dict literal"
    (let [d (compile-error "x = {\"a\": 1}")]
      (is (= 1 (:line d)))))

  (testing "tuple literal"
    (let [d (compile-error "x = (1, 2)")]
      (is (= 1 (:line d)))))

  (testing "chained assignment is not supported"
    (let [d (compile-error "x = y = 1")]
      (is (= 1 (:line d)))
      (is (= "x = y = 1" (:source d)))))

  (testing "missing RHS"
    (let [d (compile-error "x = 1\ny = \n")]
      (is (= 2 (:line d)))))

  (testing "malformed expression on the last line"
    (let [d (compile-error "x = 1\ny = 2\nx + * 3")]
      (is (= 3 (:line d)))
      (is (= "x + * 3" (:source d)))))

  (testing "top-level return is rejected as a keyword statement"
    (let [d (compile-error "return 1")]
      (is (= 1 (:line d)))
      (is (re-find #"return" (:reason d)))))

  (testing "a valid script does not throw"
    (is (nil? (compile-error "x = 1\nprint(x)\nx + 1")))))


;; ============================================================================
;; runtime errors come back on the engine, not as throws
;; ============================================================================

(deftest runtime-errors-stay-on-the-engine
  (testing "an undefined name is an engine :error, with output so far kept"
    (let [e (pyfront/run-script (engine/create) "print(1)\nx = 2\nnope + x")]
      (is (= :error (engine/status e)))
      (is (re-find #"Unable to resolve symbol" (engine/error-message e)))
      (is (= ["1"] (engine/output e)))))

  (testing "an error in a def body only shows up when called"
    (let [e (ok "def f(x): return x + missing\n1 + 1")]
      (is (= 2 (engine/value e))))
    (let [e (pyfront/run-script (engine/create)
                                "def f(x): return x + missing\nf(1)")]
      (is (= :error (engine/status e)))
      (is (re-find #"Unable to resolve symbol" (engine/error-message e)))))

  (testing "compile-script throws, run-script does not swallow that ex-info"
    (is (thrown? clojure.lang.ExceptionInfo
                 (pyfront/run-script (engine/create) "for i in range(3):\n  print(i)")))))


;; ============================================================================
;; run-script composes with the engine
;; ============================================================================

(deftest run-script-composes-with-engine
  (testing "run-script threads engine state and keeps prior stdout"
    (let [e (-> (engine/create)
                (engine/eval-source "print(0)")
                (pyfront/run-script "print(1)\n1 + 1"))]
      (is (= :ok (engine/status e)))
      (is (= ["0" "1"] (engine/output e)))
      (is (= 2 (engine/value e)))))

  (testing "a runtime error from run-script does not poison the next run"
    (let [e1 (pyfront/run-script (engine/create) "print(1)\nundefined_thing")
          e2 (pyfront/run-script e1 "x = 3\nx * 2")]
      (is (= :error (engine/status e1)))
      (is (= :ok (engine/status e2)))
      (is (= 6 (engine/value e2)))
      (is (= ["1"] (engine/output e2)))))

  (testing "two scripts on two engines do not share state"
    (is (= 5 (engine/value (ok "x = 5\nx"))))
    (is (= 4 (engine/value (ok "y = 2\ny * 2"))))))
