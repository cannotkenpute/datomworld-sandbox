(ns dao.sandbox.events
  "Module 9 — the 7-operation DaoStream contract facade over real dao.stream transports.

  A thin adapter: every read/write goes through dao.stream's IDaoStreamReader /
  IDaoStreamWriter / IDaoStreamBound protocols on a real ringbuffer transport.
  Reading never consumes; multiple cursors advance independently.

  Handles are records wrapping the live stream plus its portable identity. A
  same-process registry (atom, keyed by :dao.stream/identity) lets (attach! descriptor)
  resolve a portable descriptor map back to the live handle. Descriptors themselves
  contain only plain data and can be pr-str / read-string round-tripped.

  Notes / deviations from CONTRACT.md §3.9 (see final report):
  - dao.stream/put! returns {:result :ok :woke [...]} | {:result :full} (the contract's
    ground-truth line says :ok); both shapes are accepted.
  - ringbuffer's default eviction policy is :reject, so a bounded stream answers
    {:outcome :full} on overflow and existing cursors never gap. Passing
    :eviction-policy :evict-oldest in the create! opts enables eviction, whose
    overflow yields :gap for cursors pointing at evicted positions.
  - append! on a closed stream returns {:outcome :ended} (dao.stream throws ex-info)."
  (:require
    [dao.stream :as ds]
    [dao.stream.ringbuffer]))

(defrecord EventsHandle [stream stream-id capacity eviction-policy])

;; Same-process registry: :dao.stream/identity -> handle.
(def ^:private registry (atom {}))

(def ^:private anon-counter (atom 0))

(defn- new-identity []
  (str "sbx-event-anon-" (swap! anon-counter inc)))

(defn- register! [handle]
  (swap! registry assoc (:stream-id handle) handle)
  handle)

(defn- portable? [descriptor]
  (and (map? descriptor)
       (not (record? descriptor))
       (keyword? (:dao.stream/type descriptor))
       (string? (:dao.stream/identity descriptor))))

(defn create!
  "Create a ringbuffer-backed event stream. opts: {:capacity n|nil :identity \"…\"
  :eviction-policy :reject|:evict-oldest}. Returns a handle (also registered for attach!)."
  [{:keys [capacity identity eviction-policy]}]
  (let [id (or identity (new-identity))
        descriptor (cond-> {:type :ringbuffer :capacity capacity}
                     eviction-policy (assoc :eviction-policy eviction-policy))
        stream (ds/open! descriptor)]
    (register! (->EventsHandle stream id capacity eviction-policy))))

(defn attach!
  "Resolve a portable descriptor back to its live handle in this process.
  Throws ex-info if the descriptor is not for a sandbox event stream or its
  identity is not registered in this process."
  [descriptor]
  (when-not (portable? descriptor)
    (throw (ex-info "attach! expects a portable descriptor map"
                    {:descriptor descriptor})))
  (when-not (= :sbx.event (:dao.stream/type descriptor))
    (throw (ex-info "Descriptor is not a sandbox event stream"
                    {:descriptor descriptor})))
  (if-let [handle (get @registry (:dao.stream/identity descriptor))]
    handle
    (throw (ex-info "No live handle registered for identity"
                    {:descriptor descriptor
                     :identity (:dao.stream/identity descriptor)}))))

(defn descriptor
  "Portable descriptor for a handle — plain data only."
  [handle]
  {:dao.stream/type :sbx.event
   :dao.stream/identity (:stream-id handle)})

(defn cursor
  "Cursor starting at position 0."
  [_handle]
  {:position 0})

(defn next!
  "Read the value at cursor without consuming it.
  Maps dao.stream/next outcomes: :ok -> {:outcome :ok :value v :cursor c'},
  :blocked -> {:outcome :blocked}, :daostream/gap -> {:outcome :gap},
  :end -> {:outcome :ended}."
  [handle cursor]
  (let [r (ds/next (:stream handle) (or cursor {:position 0}))]
    (cond
      (and (map? r) (contains? r :ok))
      {:outcome :ok :value (:ok r) :cursor (:cursor r)}

      (= r :blocked) {:outcome :blocked}
      (= r :daostream/gap) {:outcome :gap}
      (= r :end) {:outcome :ended}

      :else (throw (ex-info "Unexpected dao.stream/next result" {:result r})))))

(defn- put-ok? [r]
  (or (= r :ok) (= :ok (:result r))))

(defn append!
  "Append v. Returns {:outcome :ok :position n} | {:outcome :full}.
  A closed stream yields {:outcome :ended} (dao.stream throws on put to closed)."
  [handle v]
  (let [pos (count (:stream handle))
        r (try
            (ds/put! (:stream handle) v)
            (catch clojure.lang.ExceptionInfo e
              (if (= "Cannot put to closed stream" (.getMessage e))
                ::closed
                (throw e))))]
    (cond
      (= r ::closed) {:outcome :ended}
      (put-ok? r) {:outcome :ok :position pos}
      (= :full (:result r)) {:outcome :full}
      :else (throw (ex-info "Unexpected dao.stream/put! result" {:result r})))))

(defn close!
  "Close the stream. Existing values remain readable; further reads end with :ended."
  [handle]
  (ds/close! (:stream handle))
  {:outcome :ok})

(defn to-vector
  "All currently available values, walking a fresh cursor from position 0 until
  :blocked or :ended. Non-consuming. Leading evicted positions (:gap) are
  skipped so an evict-oldest stream still returns its buffered values."
  [handle]
  (loop [cur {:position 0} acc []]
    (let [r (next! handle cur)]
      (case (:outcome r)
        :ok (recur (:cursor r) (conj acc (:value r)))
        :gap (recur (update cur :position inc) acc)
        acc))))
