(ns dao.sandbox.trace
  "Module 14 — telemetry → trace datoms.

  Runs a callable `f` with yin.vm.telemetry enabled on a private dao.stream
  ringbuffer, reads the snapshot datoms the VM emits, and re-presents them as
  compact trace events, a step count, and [e a v t m] trace datoms.

  Contract §3.14:
    (capture f)          -> [result trace-events]
    (steps trace)        -> count
    (trace-datoms trace) -> [[e a v t m] …]
    (summary trace)      -> {:steps n :events [ … ]}

  Shape of a trace: a vector of event maps, one per telemetry snapshot
  (:init emitted by create-vm, one per VM :step, :halt from the engine):
    {:e eid :type :vm/snapshot :phase kw :event kw :step n :model kw
     :vm-id kw :halted? bool :blocked? bool :t n :datoms n [:value v]}

  Notes / deviations from CONTRACT.md §3.14:
  - `capture` invokes `f` with the telemetry opts map
    {:telemetry {:stream <ringbuffer> :vm-id :sandbox}} when `f` accepts one
    argument (so the VM it constructs shares our stream), and with no
    arguments when `f` is a thunk. A thunk that never builds a
    telemetry-enabled VM yields an empty trace; the result still comes back.
  - yin.vm.telemetry emits a full CESK snapshot per VM step (control, env,
    store, k summaries — dozens to hundreds of datoms each). A trace event
    summarizes one snapshot and keeps only its datom count (:datoms); raw
    telemetry datoms are never retained or dumped.
  - `steps` counts snapshots whose :vm/phase is :step. The VM's own :vm/step
    attribute is a monotonic snapshot counter (starts at 1 on :init), not the
    number of executed steps, so it is carried through but not used to count.
  - Pure data in / pure data out: no atoms, no clock, no host state."
  (:require
    [dao.stream :as ds]
    [dao.stream.ringbuffer]))


;; =============================================================================
;; Calling f with telemetry on
;; =============================================================================

(defn- accepts-one?
  "True when f declares a 1-arg invoke. Variadic / opaque callables default to
  true (pass the telemetry opts; a 1-arg fn can always ignore them)."
  [f]
  (let [ms (try
             (.getDeclaredMethods (class f))
             (catch Throwable _ nil))]
    (cond
      (nil? ms) true
      (some #(and (= "invoke" (.getName ^java.lang.reflect.Method %))
                  (= 1 (.getParameterCount ^java.lang.reflect.Method %)))
            ms) true
      (some #(and (= "invoke" (.getName ^java.lang.reflect.Method %))
                  (= 0 (.getParameterCount ^java.lang.reflect.Method %)))
            ms) false
      :else true)))


(declare snapshot-blocks event-of)


(defn capture
  "Run f with yin.vm.telemetry enabled and collect what it emits.

  f is called with {:telemetry {:stream <ringbuffer> :vm-id :sandbox}} if it
  accepts one argument, otherwise with no arguments. Returns
  [result trace-events]. Events read from the stream before f returns are
  collected; telemetry emitted later is not observed."
  [f]
  (let [stream (ds/open! {:type :ringbuffer :capacity nil})
        opts {:telemetry {:stream stream :vm-id :sandbox}}]
    (try
      (let [result (if (accepts-one? f) (f opts) (f))
            datoms (vec (ds/->seq nil stream))]
        [result (mapv event-of (snapshot-blocks datoms))])
      (finally
        (try
          (ds/close! stream)
          (catch Throwable _ nil))))))


;; =============================================================================
;; Raw telemetry datoms -> snapshot events
;; =============================================================================

(defn- snapshot-root?
  "A snapshot block starts at the root entity's :vm/type :vm/snapshot datom.
  emit-snapshot writes each snapshot's datoms contiguously, root datoms first."
  [d]
  (and (= :vm/type (nth d 1))
       (= :vm/snapshot (nth d 2))))


(defn- snapshot-blocks
  "Partition raw datoms into [root-eid [datom …]] snapshot blocks, in stream
  order. Datoms before the first root are ignored."
  [datoms]
  (loop [ds (seq datoms)
         acc []
         cur nil]
    (if-not ds
      (if cur (conj acc cur) acc)
      (let [d (first ds)]
        (if (snapshot-root? d)
          (recur (next ds)
                 (if cur (conj acc cur) acc)
                 [(nth d 0) [d]])
          (recur (next ds)
                 acc
                 (if cur (update cur 1 conj d) cur)))))))


(defn- root-attr
  "Latest value of attr a on the snapshot root entity, or nil when absent."
  [root-datoms a]
  (when-let [d (some (fn [d] (when (= a (nth d 1)) d)) root-datoms)]
    (nth d 2)))


(defn- event-of
  [[root ds]]
  (let [root-ds (filter #(= root (nth % 0)) ds)
        v (partial root-attr root-ds)
        value (v :vm/value)]
    (cond-> {:e (long root)
             :type (v :vm/type)
             :phase (v :vm/phase)
             :event (v :vm/event)
             :step (v :vm/step)
             :model (v :vm/model)
             :vm-id (v :vm/vm-id)
             :halted? (boolean (v :vm/halted?))
             :blocked? (boolean (v :vm/blocked?))
             :t (nth (first ds) 3)
             :datoms (count ds)}
      (some? value) (assoc :value value))))


;; =============================================================================
;; Derived views
;; =============================================================================

(defn steps
  "Number of VM step snapshots in the trace (:vm/phase :step)."
  [trace]
  (count (filter #(= :step (:phase %)) trace)))


(def ^:private summary-event-keys
  [:e :phase :event :step :model :vm-id :halted? :blocked? :datoms :value])


(defn summary
  "Compact, dump-safe view of a trace: {:steps n :events [event-summary …]}."
  [trace]
  {:steps (steps trace)
   :events (mapv #(select-keys % summary-event-keys) trace)})


(defn trace-datoms
  "Trace events as canonical [e a v t m] datoms (m = 0, t monotonic from 1).

  One entity per snapshot, reusing the telemetry snapshot root's eid, with
  :trace/* attributes mirroring the event map."
  [trace]
  (let [triples
        (mapcat
          (fn [ev]
            (let [e (:e ev)]
              (cond-> [[e :trace/type :trace/event]
                       [e :trace/phase (:phase ev)]
                       [e :trace/event (:event ev)]
                       [e :trace/step (:step ev)]
                       [e :trace/model (:model ev)]
                       [e :trace/vm-id (:vm-id ev)]
                       [e :trace/halted? (:halted? ev)]
                       [e :trace/blocked? (:blocked? ev)]
                       [e :trace/datoms (:datoms ev)]]
                (some? (:value ev)) (conj [e :trace/value (:value ev)]))))
          trace)]
    (vec (map-indexed (fn [i [e a v]] [e a v (inc i) 0]) triples))))
