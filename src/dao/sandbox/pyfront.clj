(ns dao.sandbox.pyfront
  "Module 15 — dao.sandbox.pyfront: a line-structured Python script front-end
  for the Yang subset (docs/WEB.md §2A).

  The Yang subset (`yang.python`) has no statements, no assignment, no lists or
  dicts, and top-level `def`s do not persist across separate evaluations. A
  whole *script* is therefore compiled here into the one shape
  `dao.sandbox.engine/eval-program` understands:

      {:defs [\"def f(x): return x + 1\" ...]  :expr \"<one Python expression>\"}

  Supported source lines (trimmed; blank lines, `#` comments, and trailing
  `# ...` comments are skipped):

    * single-line def:   def name(params): return <expr>
    * assignment:        name = <expr>
    * augmented assign:  name += <expr> | -= | *= | /=
    * expression stmt:   <expr>            e.g. print(x * 2), f(3), x + 1

  Assignments and expression statements are desugared into nested lambda
  applications — the pattern verified in docs/WEB.md §0:

      x = e           ->  (lambda x: <rest>)(<e>)
      x += e          ->  (lambda x: <rest>)(x + (<e>))
      <expr> ; rest   ->  (lambda _: <rest>)(<expr>)

  When the last statement is an expression it becomes the script's value (the
  innermost body of the chain); otherwise the value is `None` (a trailing
  assignment is still executed, so its side effects — e.g. a print on the RHS —
  happen). `def`s are collected in source order and passed through to
  `dao.sandbox.code/program-ast` by `engine/eval-program`, so they wrap the
  desugared expression with sequential (sibling) scope: a later def can call an
  earlier one, and every def is in scope for the statements and the final
  expression. (Defs do not see names introduced by top-level assignments —
  those live inside the desugared lambdas, not around the defs. This is a
  consequence of the composition, not a bug to paper over.)

  Anything outside that shape — `if`/`for`/`while` blocks, indented lines,
  imports, multi-line defs, list/dict/tuple literals, `return` at top level,
  chained assignments, malformed expressions — throws `ex-info` whose ex-data
  carries `{:line n :source <the original line> :reason \"...\"}`. Expressions
  are pre-validated with `yang.python/compile` at their own line so a syntax
  error inside a statement is reported against the right line number rather
  than surfacing later as an anonymous engine compile error."
  (:require
    [clojure.string :as str]
    [dao.sandbox.engine :as engine]
    [yang.python :as py]))


;; ============================================================================
;; Errors
;; ============================================================================

(defn- fail
  "Throw an ex-info for an unsupported source line. ex-data: {:line :source :reason}."
  [line source reason]
  (throw (ex-info (str "Unsupported syntax at line " line ": " reason)
                  {:line line :source source :reason reason})))


;; ============================================================================
;; Line parsing helpers
;; ============================================================================

(def ^:private leading-ident
  "First identifier at the start of a (trimmed) line, if any."
  #"^([A-Za-z_][A-Za-z0-9_]*)")

(def ^:private unsupported-keywords
  "Python keywords that start statement forms the Yang subset cannot run.
  `def` is handled separately (single-line defs are supported); `lambda`,
  `True`, `False`, `None`, `and`, `or` are expression-level and allowed."
  #{"if" "elif" "else" "for" "while" "return" "import" "from" "class" "with"
    "try" "except" "finally" "pass" "break" "continue" "global" "nonlocal"
    "assert" "del" "raise" "async" "await" "yield"})

(def ^:private def-line
  "Single-line `def name(params): return <expr>` — the only def shape the
  engine's program-ast can consume."
  #"^def\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(([^)]*)\)\s*:\s*return\s+(.+)$")

(def ^:private param-list
  "Empty, or comma-separated identifiers: `x`, `x, y`."
  #"^\s*(?:[A-Za-z_][A-Za-z0-9_]*(?:\s*,\s*[A-Za-z_][A-Za-z0-9_]*)*)?\s*$")

(def ^:private aug-assign
  #"^([A-Za-z_][A-Za-z0-9_]*)\s*(\+=|-=|\*=|/=)\s*(.+)$")

(def ^:private plain-assign
  "`name = <expr>` but not `name == <expr>`."
  #"^([A-Za-z_][A-Za-z0-9_]*)\s*=(?!=)\s*(.+)$")

(defn- strip-comment
  "Drop a trailing `# ...` comment from one line, ignoring `#` inside single
  or double quoted strings. (No escape handling: the Yang tokenizer has none.)"
  [^String s]
  (loop [i 0 quote nil]
    (if (>= i (.length s))
      s
      (let [c (.charAt s i)]
        (cond
          quote (recur (inc i) (if (= c quote) nil quote))
          (or (= c \') (= c \")) (recur (inc i) c)
          (= c \#) (subs s 0 i)
          :else (recur (inc i) nil))))))

(defn- blank?
  "True for a line that is empty, whitespace-only, or only a `#` comment."
  [raw]
  (let [t (str/trim raw)]
    (or (str/blank? t) (str/starts-with? t "#"))))

(defn- check-expr!
  "Pre-validate one expression snippet with yang.python/compile so unsupported
  or malformed syntax is reported as ex-info against this line. Returns true."
  [line raw expr]
  (when (str/blank? expr)
    (fail line raw "missing expression"))
  (try
    (py/compile expr)
    true
    (catch Throwable t
      (fail line raw (str "not a supported expression: "
                          (or (ex-message t) (str t)))))))


;; ============================================================================
;; Statement classification
;; ============================================================================

(defn- parse-line
  "Classify one non-blank, non-comment source line (1-based `line-no`, `raw` is
  the original untrimmed line). Returns

    {:kind :def    :line n :source <trimmed, comment-stripped def source>}
    {:kind :assign :line n :name \"x\" :op nil|\"+\"|\"-\"|\"*\"|\"/\" :rhs \"..\"}
    {:kind :expr   :line n :expr \"..\"}

  or throws ex-info via `fail`."
  [line-no raw]
  (when (re-find #"^[\t ]" raw)
    (fail line-no raw "indented line (blocks and multi-line statements are not supported)"))
  (let [source (str/trim (strip-comment raw))
        kw (second (re-find leading-ident source))]
    (cond
      (= "def" kw)
      (let [m (re-matches def-line source)
            [_ _nm params body] m]
        (when-not m
          (fail line-no raw
                "unsupported def (only single-line `def name(params): return <expr>`)"))
        (when-not (re-matches param-list params)
          (fail line-no raw (str "unsupported parameter list `" params "`")))
        (check-expr! line-no raw body)
        {:kind :def :line line-no :source source})

      (contains? unsupported-keywords kw)
      (fail line-no raw (str "`" kw "` statements are not supported"))

      :else
      (if-let [[_ nm op rhs] (re-matches aug-assign source)]
        (do (check-expr! line-no raw rhs)
            {:kind :assign :line line-no :name nm
             :op (subs op 0 1) :rhs rhs})
        (if-let [[_ nm rhs] (re-matches plain-assign source)]
          (do (check-expr! line-no raw rhs)
              {:kind :assign :line line-no :name nm :op nil :rhs rhs})
          (do (check-expr! line-no raw source)
              {:kind :expr :line line-no :expr source}))))))


;; ============================================================================
;; Desugaring
;; ============================================================================

(defn- desugar
  "Fold assign/expr statements into nested lambda applications around `tail`
  (the final Python expression). `stmts` is in source order; the rightmost
  statement becomes the innermost wrapper."
  [stmts tail]
  (reduce (fn [rest {:keys [kind name op rhs expr]}]
            (case kind
              :assign
              (if op
                ;; (lambda x: <rest>)(x + (<rhs>))
                (format "(lambda %s: (%s))(%s %s (%s))" name rest name op rhs)
                ;; (lambda x: <rest>)(<rhs>)
                (format "(lambda %s: (%s))(%s)" name rest rhs))
              :expr
              ;; (lambda _: <rest>)(<expr>)
              (format "(lambda _: (%s))(%s)" rest expr)))
          tail
          (rseq stmts)))


;; ============================================================================
;; Public API
;; ============================================================================

(defn compile-script
  "Split a Python script (Yang subset + simple statements) into
   {:defs [\"def f(x): return x + 1\" ...]  :expr \"<one Python expression>\"}.

   Supported line kinds (trimmed, blank lines and comments skipped):
     - single-line def:  def name(params): return <expr>
     - assignment:       name = <expr>
     - augmented assign: name += <expr> | -= | *=
     - expression stmt:  <expr>                 e.g. print(x * 2), f(3), x + 1

   Desugaring: statements become nested lambda applications (see §0), defs are
   collected in source order and passed through to program-ast. If the last line
   is an expression, it is the script's value; otherwise the expr is \"None\".
   Throws ex-info with {:line n :source line} on unsupported syntax (for loops,
   if blocks, multi-line defs, imports, list/dict literals)."
  [src]
  (let [lines (str/split-lines (or src ""))]
    (loop [i 0
           parsed []]
      (if (>= i (count lines))
        (let [defs (->> parsed (filter #(= :def (:kind %))) (mapv :source))
              stmts (vec (remove #(= :def (:kind %)) parsed))
              last-stmt (peek stmts)
              last-expr? (= :expr (:kind last-stmt))
              tail (if last-expr? (:expr last-stmt) "None")
              body-stmts (if last-expr? (pop stmts) stmts)]
          {:defs defs
           :expr (desugar body-stmts tail)})
        (let [raw (nth lines i)]
          (if (blank? raw)
            (recur (inc i) parsed)
            (recur (inc i) (conj parsed (parse-line (inc i) raw)))))))))

(defn run-script
  "compile-script + dao.sandbox.engine/eval-program. (run-script engine src) -> engine'.

  Syntax errors (unsupported lines) throw ex-info with :line from compile-script.
  Evaluation errors (undefined names, VM faults, malformed defs) come back on
  the returned engine as :engine/status :error, exactly like eval-program."
  [engine src]
  (let [{:keys [defs expr]} (compile-script src)]
    (engine/eval-program engine defs expr)))
