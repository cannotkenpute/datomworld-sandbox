(ns dao.sandbox.engine
  "Module 7 — Yin VM execution for the dao.sandbox prototype.

  An engine is a plain map holding one Yin semantic VM plus the result of the
  last evaluation:

    {:engine/vm     <yin vm>
     :engine/value  v
     :engine/status :ok | :error | :empty
     :engine/error  string | nil
     :engine/output [string ...]
     :engine/env    {sym v}}

  Everything here is plain data in / plain data out. Captured stdout is a
  DaoStream: `create` opens an unbounded ringbuffer (dao.stream/open!) and the
  custom `print` primitive appends one line per call with dao.stream/put!,
  returning nil like Python's print. `output` reads that stream from cursor
  position 0 with dao.stream/next — non-destructive, so reading never consumes
  and any number of readers see the same lines. No atoms live in the engine
  map; the only state is the VM record (which itself keeps its streams in
  :store) plus the append-only stdout stream.

  Honest limits (see CONTRACT.md): the Yang Python subset has no statements,
  no assignment, and `def` does not persist across separate `vm/eval` calls.
  Multi-def programs are therefore composed into one nested-lambda AST by
  dao.sandbox.code/program-ast (module 6) and evaluated in a single pass; a
  local fallback does the same composition if module 6 is not on the classpath
  yet. No OS isolation, no capabilities here — this namespace only runs code it
  is handed."
  (:require
    [clojure.string :as str]
    [dao.stream :as ds]
    [yang.python :as py]
    [yin.vm :as vm]
    [yin.vm.semantic :as sem]))

(def ^:private stdout-stream-key
  "Store key (inside the Yin VM record's :store) holding the stdout DaoStream."
  :engine/stdout)


;; =============================================================================
;; VM construction / stdout stream
;; =============================================================================

(defn- print-primitive
  "Build the custom `print` primitive: appends one line to the stdout
  DaoStream and returns nil, matching Python's print. Appending is
  generative — no recipient is named and nothing is consumed."
  [out-stream]
  (fn [& args]
    (ds/put! out-stream (str/join " " (map str args)))
    nil))

(defn- make-vm
  "Create a fresh Yin semantic VM with our print primitive merged on top of the
  stock primitives (sem/create-vm replaces the primitive table wholesale, so
  arithmetic etc. must be carried over explicitly) and the stdout stream parked
  in the VM store."
  [env out-stream]
  (let [prims (merge vm/primitives
                     {'print (print-primitive out-stream)})]
    (-> (sem/create-vm {:env env
                        :primitives prims})
        (assoc-in [:store stdout-stream-key] out-stream))))

(defn- stdout-stream
  "The append-only stdout stream for this engine (nil if the VM lost it)."
  [engine]
  (get-in engine [:engine/vm :store stdout-stream-key]))

(defn- read-lines
  "Read every line currently on the stdout stream from cursor position 0.
  Reading is cursor-based and non-destructive: the cursor advances, the stream
  is untouched, so this can be called any number of times."
  [stream]
  (if (nil? stream)
    []
    (loop [cursor {:position 0}
           acc []]
      (let [res (ds/next stream cursor)]
        (if (map? res)
          (recur (:cursor res) (conj acc (:ok res)))
          (vec acc))))))

(defn- refresh-output
  "Rebuild :engine/output as a snapshot read of the stdout stream."
  [engine]
  (assoc engine :engine/output (read-lines (stdout-stream engine))))

(defn- error-text
  "Human readable message from any Throwable; never blank, never nil."
  [^Throwable t]
  (let [m (ex-message t)]
    (if (str/blank? m)
      (let [s (str t)]
        (if (str/blank? s) (.getName (class t)) s))
      m)))


;; =============================================================================
;; Public API — lifecycle
;; =============================================================================

(defn create
  "Create a fresh engine: a new VM, a fresh stdout stream, no bindings."
  []
  (let [out-stream (ds/open! {:type :ringbuffer :capacity nil})
        vm (make-vm {} out-stream)]
    {:engine/vm vm
     :engine/value nil
     :engine/status :empty
     :engine/error nil
     :engine/output []
     :engine/env {}}))

(defn status
  "Execution status of the last evaluation: :empty (never run), :ok or :error."
  [engine]
  (:engine/status engine))

(defn value
  "Value produced by the last successful evaluation (nil otherwise)."
  [engine]
  (:engine/value engine))

(defn error-message
  "Error message of the last evaluation, or nil when it succeeded."
  [engine]
  (:engine/error engine))

(defn output
  "All lines captured from print(...) since create, in call order, as of this
  engine state. This is the snapshot materialized by reading the stdout
  DaoStream from cursor 0 after the last evaluation (non-destructive read), so
  older engine states keep their own output and stay immutable."
  [engine]
  (:engine/output engine))

(defn bindings
  "Host bindings currently merged into the VM environment (scalars only)."
  [engine]
  (:engine/env engine))


;; =============================================================================
;; Public API — bindings
;; =============================================================================

(defn bind
  "Bind a scalar host value to a name in the VM's environment. The name should
  be a symbol (strings are coerced). Only scalars work — the Yin semantic VM
  resolves env values directly and a closure placed in :env does not resolve."
  [engine sym v]
  (let [s (if (symbol? sym) sym (symbol (str sym)))
        env' (assoc (:engine/env engine) s v)]
    (-> engine
        (assoc :engine/env env')
        (assoc-in [:engine/vm :env] env'))))


;; =============================================================================
;; Public API — evaluation
;; =============================================================================

(defn- fail
  "Turn a thrown failure into an engine with :engine/status :error. Keeps the
  previous VM (the failed eval's VM state is discarded) so the engine stays
  usable for later evaluations. Never throws."
  [engine ^Throwable t]
  (-> engine
      (assoc :engine/status :error
             :engine/error (error-text t)
             :engine/value nil)
      refresh-output))

(defn eval-ast
  "Evaluate a Yang/Yin AST on the engine's VM. Returns engine'. Compile or VM
  failures set :engine/status :error with a message instead of throwing."
  [engine ast]
  (try
    (let [vm' (vm/eval (:engine/vm engine) ast)
          val (vm/value vm')]
      (-> engine
          (assoc :engine/vm vm'
                 :engine/value val
                 :engine/status :ok
                 :engine/error nil)
          refresh-output))
    (catch Throwable t
      (fail engine t))))

(defn eval-source
  "Compile Python source with yang.python and evaluate it. Compile errors and
  VM exceptions both become :engine/status :error, never a throw."
  [engine src]
  (let [compiled (try
                   {:ast (py/compile src)}
                   (catch Throwable t
                     {:error t}))]
    (if-let [e (:error compiled)]
      (fail engine e)
      (eval-ast engine (:ast compiled)))))

;; --- program composition (module 6 interop + fallback) ----------------------

(defn- code-program-ast
  "Resolve dao.sandbox.code/program-ast at call time. Module 6 owns program
  composition; resolving lazily means engine loads and tests pass before or
  after that namespace exists. Returns nil if module 6 is unavailable."
  []
  (try
    (requiring-resolve 'dao.sandbox.code/program-ast)
    (catch Throwable _
      nil)))

(def ^:private def-pattern
  "Single-line `def name(params): return body` — the only def shape the Yang
  Python subset compiles."
  #"(?s)\s*def\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(([^)]*)\)\s*:\s*return\s+(.+?)\s*")

(defn- parse-def
  [src]
  (if-let [[_ name params body] (re-matches def-pattern src)]
    {:name name :params params :body body}
    (throw (ex-info (str "Cannot parse def: " src) {:source src}))))

(defn- fallback-program-ast
  "Local nested-lambda composition, matching the verified pattern:
    (lambda f: (lambda g: <expr>)(lambda y: <body-g>))(lambda x: <body-f>)
  Only used when dao.sandbox.code/program-ast cannot be resolved."
  [defs expr]
  (let [parsed (mapv parse-def defs)
        composed (reduce (fn [inner {:keys [name params body]}]
                           (str "(lambda " name ": (" inner "))(lambda " params ": " body ")"))
                         expr
                         (rseq parsed))]
    (py/compile composed)))

(defn- program-ast
  "Compose defs + expr into one AST, preferring module 6's program-ast."
  [defs expr]
  (if-let [f (code-program-ast)]
    (f (vec defs) expr)
    (fallback-program-ast (vec defs) expr)))

(defn eval-program
  "Evaluate a program of `def` sources plus a final expression in one AST
  (top-level defs do not survive separate evals, so they are composed into a
  single nested-lambda AST before execution). Failures set :engine/status
  :error instead of throwing."
  [engine defs expr]
  (let [compiled (try
                   {:ast (program-ast defs expr)}
                   (catch Throwable t
                     {:error t}))]
    (if-let [e (:error compiled)]
      (fail engine e)
      (eval-ast engine (:ast compiled)))))
