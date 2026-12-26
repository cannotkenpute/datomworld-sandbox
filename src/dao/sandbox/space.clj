(ns dao.sandbox.space
  "DaoSpace: a tuple space where writes are generative and reads are associative.

  Stigmergy model. A writer never names a recipient: `write!` appends a tuple
  to that writer's own log and returns the new space. A reader never names an
  address: `match` describes the shape of the tuples it wants (a positional
  template where the symbol `_` matches any single value) and gets back every
  tuple, from any writer, that fits — in write order.

  Nothing is ever removed. There is no `take!`/`in!`: a claim is just another
  write appended to the claimer's own log, which is why `all` and `match`
  keep returning the original post after it has been claimed.

  The space is plain data (a map with a vector of `[writer tuple]` entries);
  every operation is pure and returns a new space."
  (:refer-clojure :exclude [read]))

(defn- as-tuple
  "Coerce a sequential tuple to a vector. Rejects strings, maps and other
  seqables that are not meant to be tuples."
  [x]
  (when-not (or (vector? x) (list? x) (seq? x))
    (throw (IllegalArgumentException.
            (str "tuple must be a vector (or list/seq), got " (pr-str x)))))
  (vec x))

(defn create
  "A fresh, empty space. Plain data; no atoms, no mutation."
  []
  {:space/type :dao.space
   :space/entries []})

(defn- check-space [space]
  (when-not (and (map? space) (= :dao.space (:space/type space)))
    (throw (IllegalArgumentException.
            (str "not a DaoSpace: " (pr-str space))))))

(defn write!
  "Generatively write `tuple` into `writer`'s own log. No recipient is named;
  the space is returned unchanged-in-place and a new space is returned.
  Any width (including 0) is allowed; tuples are stored as vectors."
  [space writer tuple]
  (check-space space)
  (let [t (as-tuple tuple)]
    (assoc space :space/entries (conj (:space/entries space) [writer t]))))

(defn read
  "All tuples in `writer`'s own log, in the order that writer wrote them.
  Unknown writers have an empty log."
  [space writer]
  (check-space space)
  (into [] (comp (filter (fn [[w _]] (= w writer)))
                 (map second))
        (:space/entries space)))

(defn all
  "Every tuple in the space, across all writers' logs, in global write order."
  [space]
  (check-space space)
  (mapv second (:space/entries space)))

(defn- wildcard? [x]
  (and (symbol? x) (nil? (namespace x)) (= "_" (name x))))

(defn- position-match? [template-value tuple-value]
  (or (wildcard? template-value)
      (= template-value tuple-value)))

(defn- tuple-match? [template tuple]
  (and (= (count template) (count tuple))
       (every? true? (map position-match? template tuple))))

(defn match
  "Associatively find tuples from every writer's log whose width equals the
  template's width and whose values agree position by position, in write
  order. The symbol `_` in a template position matches any single value.
  Template matching is flat (one-level positional): `_` is not interpreted
  inside nested collections, and a literal `_` in a tuple cannot be escaped —
  use a non-`_` tag if you need to store the symbol itself."
  [space template]
  (check-space space)
  (let [tpl (as-tuple template)]
    (filterv (fn [tuple] (tuple-match? tpl tuple)) (all space))))
