(ns dao.sandbox.lease
  "DaoLease: leases as pure data.

  A lease *book* is a map `{:leases {id lease-map}}`. There is no lease server and
  no background reaper: every operation here is a pure function from
  (book, args, now) to a new book, and `now` (epoch ms) is always an argument.
  Nothing in this namespace reads a clock.

  `judge` is the whole policy engine: one step function the possessor runs when
  it wants to know which leases are dead. Reclaim causes, first that holds wins:

    :release  the holder released the lease
    :cap      now - granted-at >= max-tenure-ms
    :policy   the lease's :lease/policy fn returns truthy for (lease, now)
    :silence  now - renewed-at > duration-ms

  A lease pending reclaim (state \"released\") already carries its cause and keeps
  it; a lease already reclaimed keeps its cause and is never reclaimed twice.

  Lease map (at least):
    {:lease/id string :lease/holder string
     :lease/duration-ms long|nil :lease/max-tenure-ms long|nil
     :lease/granted-at long :lease/renewed-at long
     :lease/state \"granted\"|\"released\"|\"reclaimed\"
     :lease/cause kw|nil            ; set on release (pending) and on reclaim
     :lease/released-at long|nil
     :lease/reclaimed-at long|nil
     :lease/policy (fn [lease now] truthy)|nil}
  A nil duration-ms disables :silence; a nil max-tenure-ms disables :cap.")

(defn lease
  "Lease map for `id` in `book`, or nil."
  [book id]
  (get-in book [:leases id]))

(defn state
  "Lease state string (\"granted\" | \"released\" | \"reclaimed\"), or nil for an
  unknown lease id."
  [book id]
  (get (lease book id) :lease/state))

(defn- granted? [l]
  (= "granted" (:lease/state l)))

(defn- held-by? [l holder]
  (= holder (:lease/holder l)))

(defn- past-cap?
  "True when the lease has reached (or passed) its maximum tenure.
  `>=` per contract: now - granted-at >= max-tenure-ms."
  [l now]
  (let [cap (:lease/max-tenure-ms l)
        g (:lease/granted-at l)]
    (and (some? cap) (some? g) (some? now)
         (>= (- now g) cap))))

(defn- silent?
  "True when the holder has been quiet for longer than the silence window.
  Strict `>` per contract: now - renewed-at > duration-ms."
  [l now]
  (let [d (:lease/duration-ms l)
        r (:lease/renewed-at l)]
    (and (some? d) (some? r) (some? now)
         (> (- now r) d))))

(defn- policy?
  "True when the lease map carries a :lease/policy fn that returns truthy for
  (lease, now)."
  [l now]
  (when-let [f (:lease/policy l)]
    (boolean (f l now))))

(defn grant
  "Grant (or re-grant) the lease described by `spec` at `now`.
  `spec` carries :lease/id, :lease/holder, :lease/duration-ms,
  :lease/max-tenure-ms and optionally :lease/policy. Extra keys are preserved.
  Returns a new book; `book` is not mutated."
  [book spec now]
  (let [id (:lease/id spec)]
    (assoc-in book [:leases id]
              (-> spec
                  (dissoc :lease/cause :lease/released-at :lease/reclaimed-at)
                  (merge {:lease/state "granted"
                          :lease/granted-at now
                          :lease/renewed-at now})))))

(defn renew
  "Renew the lease at `now`. Only applies when the lease is granted, `holder`
  matches, and `now` is still before the cap (now - granted-at < max-tenure-ms).
  A renewal resets the silence window (renewed-at := now); it never moves the cap.
  Otherwise returns `book` unchanged."
  [book id holder now]
  (let [l (lease book id)]
    (if (and (granted? l)
             (held-by? l holder)
             (not (past-cap? l now)))
      (assoc-in book [:leases id] (assoc l :lease/renewed-at now))
      book)))

(defn release
  "Holder releases the lease at `now`. Only applies when the lease is granted and
  `holder` matches. The lease becomes \"released\" (pending reclaim) with cause
  :release recorded; the next `judge` reclaims it. Otherwise `book` unchanged."
  [book id holder now]
  (let [l (lease book id)]
    (if (and (granted? l) (held-by? l holder))
      (assoc-in book [:leases id]
                (assoc l
                       :lease/state "released"
                       :lease/released-at now
                       :lease/cause :release))
      book)))

(defn- cause-for
  "Reclaim cause for a lease that still has to be reclaimed, or nil when the
  lease stays as it is (alive, or already reclaimed). Precedence:
  :release -> :cap -> :policy -> :silence."
  [l now]
  (cond
    ;; Already reclaimed: never reclaimed twice, cause frozen.
    (= "reclaimed" (:lease/state l)) nil
    ;; Pending reclaim: keeps the cause it was given at release.
    (= "released" (:lease/state l)) (or (:lease/cause l) :release)
    (not (granted? l)) nil
    (past-cap? l now) :cap
    (policy? l now) :policy
    (silent? l now) :silence
    :else nil))

(defn judge
  "Run the lease policy at `now`. Returns
    {:book book' :reclaimed [{:lease/id id :lease/cause kw} ...]}
  where `book'` has every dead lease marked \"reclaimed\" with its cause (and
  :lease/reclaimed-at now), and `reclaimed` lists them in id order. Leases that
  were already reclaimed are skipped: their :lease/cause and :lease/reclaimed-at
  are untouched and they never appear in `reclaimed` again. When nothing is
  reclaimed the original book is returned as-is."
  [book now]
  (let [ids (sort-by str (keys (:leases book)))]
    (reduce
     (fn [{:keys [book reclaimed]} id]
       (let [l (get-in book [:leases id])
             c (cause-for l now)]
         (if c
           {:book (assoc-in book [:leases id]
                            (assoc l
                                   :lease/state "reclaimed"
                                   :lease/cause c
                                   :lease/reclaimed-at now))
            :reclaimed (conj reclaimed {:lease/id id :lease/cause c})}
           {:book book :reclaimed reclaimed})))
     {:book book :reclaimed []}
     ids)))
