(ns dao.sandbox.code
  "Module 6 — dao.sandbox.code: the Yang Python front-end.

  Turns Python source in the Yang subset (literals, variables, arithmetic,
  comparisons, and/or, lambda, def->lambda, calls, ternary) into Yin
  Universal AST maps, datoms, content hashes, and small structural queries.

  Honest note about the subset: in this Datom.World checkout `def` compiles to
  a lambda and does NOT persist across `vm/eval` calls, and Yang Python has no
  statements/assignment/lists/dicts.  So a multi-def program is composed by
  `program-ast` into one AST of nested lambda applications:
      ((lambda f: ((lambda g: <expr>) <g-lambda>)) <f-lambda>)
  which gives sequential (sibling) scope: a later def can call an earlier one.
  Self-recursion is *not* provided by this composition (there is no
  fixed-point combinator here); callers that need it must compile the def with
  `yang.python/compile` directly."
  (:require
    [clojure.string :as str]
    [yang.python :as py]
    [yin.vm :as vm]))


;; ============================================================================
;; Compilation
;; ============================================================================

(defn compile-source
  "Compile a Python source string to Yin Universal AST via yang.python/compile."
  [src]
  (py/compile src))


(defn def->lambda
  "Compile a single Python `def` source to its lambda AST.

  \"def f(x): return x + 1\" ->
    {:name 'f
     :ast  {:type :lambda :params ['x] :body <body ast>}}

  The returned :ast is the value bound to the name; it is what `program-ast`
  passes to the binder lambda."
  [src]
  (let [program (py/parse-program (py/tokenize src))
        stmts (:stmts program)
        node (first stmts)]
    (when-not (= :def (:py-type node))
      (throw (ex-info "def->lambda expects a single Python def form"
                      {:source src :node node})))
    (when (> (count stmts) 1)
      (throw (ex-info "def->lambda expects exactly one def form"
                      {:source src :count (count stmts)})))
    {:name (:name node)
     :ast {:type :lambda
           :params (:params node)
           :body (py/compile-suite (:body node) true)}}))


(defn- def-decl->entry
  "Normalise a program-ast def declaration to {:name <sym> :ast <lambda ast>}."
  [d]
  (cond
    (string? d) (def->lambda d)
    (and (map? d) (contains? d :name) (contains? d :ast)) d
    :else (throw (ex-info "program-ast defs must be source strings or {:name :ast} maps"
                          {:def d}))))


(defn- bind-ast
  "Build ((lambda <name>: <body-ast>) <def-ast>) — the nested lambda
  application that binds a def name around the rest of the program."
  [name def-ast body-ast]
  {:type :application
   :operator {:type :lambda :params [name] :body body-ast}
   :operands [def-ast]})


(defn program-ast
  "Compose def declarations and a final expression into a single AST.

  `defs` is a vector of Python def sources (or {:name :ast} maps from
  def->lambda) and `expr` is the final Python expression source.  The result is
  nested lambda applications so every def shares scope:

    (program-ast [\"def f(x): return x + 10\"
                  \"def g(x): return f(x) * 2\"] \"g(5)\")
    => ((lambda f: ((lambda g: g(5)) (lambda x: f(x) * 2)))
          (lambda x: x + 10))

  This evaluates to 30 on yin.vm.semantic: each def's body is evaluated inside
  the binder scope of all earlier defs, so g's closure captures f.

  Note: sequential nesting, not recursion -- a def cannot call itself."
  [defs expr]
  (let [entries (mapv def-decl->entry defs)
        expr-ast (cond
                   (string? expr) (py/compile expr)
                   (map? expr) expr
                   :else (throw (ex-info "program-ast expr must be a source string or AST map"
                                         {:expr expr})))]
    (reduce (fn [body {:keys [name ast]}]
              (bind-ast name ast body))
            expr-ast
            (rseq entries))))


;; ============================================================================
;; Datoms and hashing
;; ============================================================================

(defn ast-datoms
  "Convert an AST to its Yin datom vector ([e a v t m] 5-tuples)."
  [ast]
  (vm/ast->datoms ast))


(defn- canon
  "Canonical, key-order-independent data form for hashing.  Maps are converted
  to sorted maps so two logically identical ASTs hash the same."
  [x]
  (cond
    (map? x)
    (into (sorted-map-by (fn [a b] (compare (pr-str a) (pr-str b))))
          (map (fn [[k v]] [k (canon v)]) x))

    (vector? x) (mapv canon x)
    (sequential? x) (mapv canon x)
    :else x))


(defn- sha256-hex
  [^String s]
  (let [digest (java.security.MessageDigest/getInstance "SHA-256")
        bytes (.digest digest (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) bytes))))


(defn ast-hash
  "Deterministic content hash of an AST: \"sha256:<64 hex>\".
  Key order in AST maps does not affect the hash."
  [ast]
  (str "sha256:" (sha256-hex (pr-str (canon ast)))))


(defn round-trip
  "AST -> datoms -> AST.  Used for the datom-native claim; for ASTs produced by
  this namespace the result is equal to the input AST."
  [ast]
  (vm/datoms->ast (vm/ast->datoms ast)))


;; ============================================================================
;; Queries over AST datoms
;; ============================================================================

(defn- as-datoms
  "Accept a datom vector (or an AST map for convenience)."
  [datoms-or-ast]
  (if (map? datoms-or-ast)
    (vm/ast->datoms datoms-or-ast)
    (vec datoms-or-ast)))


(defn- z-lambda?
  "True when eid is the Z fixed-point combinator lambda from yang.python
  (params [f], body ((lambda [x] ...) (lambda [x] ...))).  Used only to
  recognise defs in ASTs that went through yang.python/compile's Z wrapping."
  [get-attr eid]
  (let [params (get-attr eid :yin/params)
        body (get-attr eid :yin/body)
        op (when body (get-attr body :yin/operator))
        args (when body (get-attr body :yin/operands))]
    (and (= :lambda (get-attr eid :yin/type))
         (= ['f] params)
         (= :application (get-attr body :yin/type))
         (= :lambda (get-attr op :yin/type))
         (= ['x] (get-attr op :yin/params))
         (vector? args)
         (= 1 (count args))
         (= :lambda (get-attr (first args) :yin/type))
         (= ['x] (get-attr (first args) :yin/params)))))


(defn functions
  "Scan AST datoms for function definitions and return
  [{:name \"f\" :params [\"x\"] :eid <n>} ...].

  Recognised shapes:
    A) ((lambda f: ...) (lambda x: body))  -- this namespace's program-ast
       (also `(lambda f: ...) applied`), the binder lambda names the function;
    B) yang.python/compile's dyadic def wrapping: an application of the Z
       combinator to `(lambda f: (lambda x: body))`.

  :eid is the entity id of the lambda that binds the function name.  Results
  are in datom pre-order (definition order) and de-duplicated by name+params."
  [datoms]
  (let [datoms (as-datoms datoms)
        {:keys [by-entity get-attr]} (vm/index-datoms datoms)
        eids (distinct (map first datoms))
        entry-of
        (fn [e]
          (let [t (get-attr e :yin/type)]
            (cond
              ;; B: Z-wrapped dyadic def, found from the application of Z to
              ;; (lambda f: (lambda x: body)).  `e` is that application.
              (and (= t :application)
                   (z-lambda? get-attr (get-attr e :yin/operator)))
              (let [ops (get-attr e :yin/operands)
                    binder (when (and (vector? ops) (= 1 (count ops)))
                             (first ops))
                    bparams (when binder (get-attr binder :yin/params))
                    inner (when binder (get-attr binder :yin/body))]
                (when (and (= :lambda (get-attr binder :yin/type))
                           (vector? bparams) (= 1 (count bparams))
                           (symbol? (first bparams))
                           (= :lambda (get-attr inner :yin/type)))
                  {:name (name (first bparams))
                   :params (mapv name (get-attr inner :yin/params))
                   :eid binder}))

              ;; A: ((lambda name: rest) (lambda params: body))
              (and (= t :application)
                   (= :lambda (get-attr (get-attr e :yin/operator) :yin/type)))
              (let [op (get-attr e :yin/operator)
                    op-params (get-attr op :yin/params)
                    ops (get-attr e :yin/operands)]
                (when (and (vector? op-params) (= 1 (count op-params))
                           (symbol? (first op-params))
                           (not= '_ (first op-params))
                           (vector? ops) (= 1 (count ops))
                           (= :lambda (get-attr (first ops) :yin/type)))
                  (let [arg-params (get-attr (first ops) :yin/params)]
                    ;; Skip the Z pattern (operator params == operand params)
                    ;; and the sequence-lambda wrapper `(lambda _: ...)`.
                    (when (and (vector? arg-params)
                               (not= op-params arg-params))
                      {:name (name (first op-params))
                       :params (mapv name arg-params)
                       :eid op}))))

              :else nil)))
        found (keep (fn [e] (when (contains? by-entity e) (entry-of e))) eids)]
    (vec (vals (reduce (fn [acc {:keys [name params] :as f}]
                         (if (contains? acc [name params])
                           acc
                           (assoc acc [name params] f)))
                       (array-map)
                       found)))))


(defn find-references
  "Find AST nodes that reference `name` (string or symbol).

  Returns [{:eid <n> :type :variable} ...] for every variable AST node whose
  :yin/name is `name`, in datom order.  The function's own binder lambda is a
  definition, not a reference, so it is not included."
  [datoms name]
  (let [datoms (as-datoms datoms)
        sym (if (symbol? name) name (symbol (str name)))
        seen (volatile! #{})]
    (vec
      (keep (fn [[e a v _ _]]
              (when (and (= a :yin/name) (= v sym) (not (contains? @seen e)))
                (vswap! seen conj e)
                {:eid e :type :variable}))
            datoms))))
