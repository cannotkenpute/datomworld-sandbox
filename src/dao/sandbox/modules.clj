(ns dao.sandbox.modules
  "Per-run Python imports. No host module loader, display or filesystem access."
  (:require [clojure.string :as str]
            [dao.sandbox.pyfront :as pyfront]))

(defn- fail [message] (throw (ex-info message {})))

(defn- label-text [v]
  (when-not (or (string? v) (number? v) (boolean? v)) (fail "Expected text or a number"))
  (let [s (str v)]
    (when (> (count s) 2048) (fail "Widget text too long"))
    s))

(defn- tkinter [window]
  (let [widgets (atom {})
        widget (fn [id kind]
                 (let [w (get @widgets id)]
                   (when-not (= kind (:kind w)) (fail (str "Expected Tk " (name kind)))) w))
        create (fn [data]
                 (when (>= (count @widgets) 64) (fail "Too many Tk widgets"))
                 (let [id (gensym "widget")]
                   (swap! widgets assoc id data) id))]
    {"Tk" (fn [] (create {:kind :root :title "tk" :packed []}))
     "Label" (fn [parent text]
               (widget parent :root)
               (create {:kind :label :parent parent :text (label-text text)}))
     :methods {'__tk_pack (fn [id]
                            (let [parent (:parent (widget id :label))]
                              (swap! widgets update-in [parent :packed]
                                     #(if (some #{id} %) % (conj % id))) nil))
               '__tk_title (fn [id title]
                             (widget id :root)
                             (swap! widgets assoc-in [id :title] (label-text title)) nil)
               '__tk_mainloop (fn [id]
                                (let [{:keys [title packed]} (widget id :root)]
                                  (reset! window {:title title :labels (mapv #(:text (widget % :label)) packed)})
                                  nil))}}))

(defn- load-module [module window]
  (case module
    "tkinter" (tkinter window)
    "math" {"sqrt" #(Math/sqrt (double %)) "sin" #(Math/sin (double %))
            "cos" #(Math/cos (double %)) "floor" #(long (Math/floor (double %)))
            "ceil" #(long (Math/ceil (double %))) "pow" #(Math/pow (double %1) (double %2))}
    (fail (str "No Yin.VM module named '" module "'. Available subsets: tkinter, math."))))

(defn resolve-source [src window]
  (let [loaded (atom {})
        bindings (atom {})
        install (fn [module alias member]
                  (let [exports (or (get @loaded module) (load-module module window))]
                    (swap! loaded assoc module exports)
                    (when (and member (not (contains? exports member)))
                      (fail (str "No Yin.VM export " module "." member)))
                    (doseq [[k v] (dissoc exports :methods) :when (or (not member) (= member k))]
                      (swap! bindings assoc (symbol (if member (or alias k) (str (or alias module) "." k))) v))
                    (swap! bindings merge (:methods exports))))
        lines (for [raw (str/split-lines src)]
                (let [line (str/trimr (pyfront/strip-comment raw))]
                  (if-let [[_ from items] (re-matches #"(?:from\s+(\w+)\s+)?import\s+(.+)" line)]
                    (do (doseq [item (str/split items #",")]
                          (let [[_ id alias] (re-matches #"([a-zA-Z_]\w*)(?:\s+as\s+([a-zA-Z_]\w*))?" (str/trim item))]
                            (when-not id (fail "Unsupported Python import syntax"))
                            (install (or from id) alias (when from id)))) "")
                    line)))
        source (str/join "\n" lines)]
    {:source source :bindings @bindings :tk? (contains? @loaded "tkinter")}))

(defn tk-tokens [tokens]
  ;; Rewrite method receivers and the Label text keyword, never quoted text.
  (loop [[a b c & more :as xs] (seq tokens) out []]
    (if-not a out
      (let [[_ id method] (when (= :identifier (first a))
                            (re-matches #"(\w+)\.(pack|title|mainloop)" (second a)))]
        (cond
          (and method (= :lparen (first b)))
          (recur (nnext xs) (cond-> (conj out [:identifier (str "__tk_" method)] b [:identifier id])
                              (not= :rparen (first c)) (conj [:comma ","])))
          (and (= :comma (first a)) (= b [:identifier "text"]) (= c [:operator "="]))
          (recur more (conj out a))
          :else (recur (next xs) (conj out a)))))))
