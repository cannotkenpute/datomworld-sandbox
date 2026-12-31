(ns dao.sandbox.languages
  "Trusted source frontends. Only the child worker compiles or executes input."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [dao.sandbox.pyfront :as pyfront]
            [dao.sandbox.modules :as modules]
            [yang.python :as py]
            [yang.clojure :as clj]
            [yang.php :as php]
            [yin.box.runtime.python3.compiler :as python]
            [yin.vm :as vm]
            [yin.vm.semantic :as sem])
  (:import [java.io PushbackReader StringReader]))

(defn- compile-clj [source]
  ;; Data only: no JVM reader eval, load-string, host macros or class resolution.
  (with-open [in (PushbackReader. (StringReader. source))]
    (let [end (Object.)]
      (loop [forms []]
        (let [form (edn/read {:eof end} in)]
          (if (identical? end form)
            (clj/compile (cons 'do forms))
            (recur (conj forms form))))))))

(defn- prepare-line [marker line]
  (let [line (pyfront/strip-comment line)]
    (if-let [[_ indent target op rhs]
             (re-matches #"^(\s*)([A-Za-z_]\w*)\s*([+*/-]?)=(?!=)\s*(.+)$" line)]
      (let [value (if (empty? op) rhs (str target " " op " (" rhs ")"))]
        (str indent marker "(" target ", " value ")"))
      (str/replace-first line #"^(\s*)elif\b" "$1else: if"))))

(defn- lower-binding [marker node]
  ;; Yang sequences statements as (lambda _: rest)(stmt). Bind the RHS to
  ;; the actual target instead. The generated marker is never a VM primitive.
  (let [binding? #(= marker (get-in % [:operator :name]))]
    (cond
      (and (= :application (:type node)) (= ['_] (get-in node [:operator :params]))
           (binding? (first (:operands node))))
      (let [[target rhs] (:operands (first (:operands node)))]
        (-> node (assoc-in [:operator :params] [(:name target)]) (assoc :operands [rhs])))

      (binding? node)
      {:type :application :operator {:type :lambda :params ['_] :body {:type :literal :value nil}}
       :operands [(second (:operands node))]}

      :else node)))

(defn- compile-python [{:keys [source tk?]}]
  (let [src source
        marker (gensym "__yin_bind_")
        source (str/join "\n" (map #(prepare-line marker %) (str/split-lines src)))
        feature (python/detect-unsupported source)]
    (when (and feature (not= feature :conditionals))
      (throw (ex-info (str "Unsupported Python feature: " (name feature)) {})))
    (let [ast (-> source py/tokenize (cond-> tk? modules/tk-tokens)
                  py/parse-program py/compile-program)]
      (walk/prewalk #(if (map? %) (lower-binding marker %) %) ast))))

(defn- compile-php [src]
  ;; Yang matches '<' as an operator before checking for the opening tag.
  (php/compile (-> src (str/replace-first #"^\s*<\?php\b" "")
                    (str/replace #"\?>\s*$" ""))))

(def frontends {"clj" compile-clj "cljc" compile-clj "php" compile-php "py" compile-python})

(defn- display [v]
  (cond (map? v) "<record>" (fn? v) "<function>"
        :else (binding [*print-length* 80 *print-level* 5] (str v))))

(defn evaluate [path src]
  (let [ext (some->> (str/lower-case path) (re-find #"\.([^./]+)$") second)
        frontend (get frontends ext)
        output (atom [])
        remaining (atom 65536)
        emit (fn [& xs]
               (let [line (str/join " " (map display xs))]
                 (when (neg? (swap! remaining - (inc (alength (.getBytes line "UTF-8")))))
                   (throw (ex-info "Output exceeds 64 KiB" {})))
                 (swap! output conj line) nil))]
    (try
      (when-not frontend
        (throw (ex-info (str "No Yin.VM frontend for " path ". Available: "
                             (str/join ", " (sort (keys frontends)))) {})))
      (let [window (atom nil)
            context (when (= ext "py") (modules/resolve-source src window))
            ast (frontend (or context src))
            primitives (merge (dissoc vm/primitives 'require) (:bindings context) {'print emit 'println emit})
            machine (sem/create-vm {:primitives primitives})
            v (vm/value (vm/eval machine ast))]
        {:status :ok :output @output
         :value (cond @window {:yinWindow @window}
                      (or (nil? v) (string? v) (boolean? v) (number? v)) v
                      :else (display v))})
      (catch Throwable t
        {:status :error :output @output :error (or (ex-message t) "Yin.VM evaluation failed")}))))