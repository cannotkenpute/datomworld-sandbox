(ns dao.sandbox.api
  "Module 10 — request/response ops over dao.stream.apply.

   Transport-agnostic: a pair is just two dao.stream objects (a request stream
   the callee reads and a response stream the caller reads). Nothing here knows
   what an op means — the caller supplies a handler of
     (fn [state op args] -> [state' result])
   and this namespace only transports the op keyword and its args to it.

   Request and response payloads are dao.stream.apply maps
   (:dao.stream.apply/id, :dao.stream.apply/op, :dao.stream.apply/args /
    :dao.stream.apply/value); constructors and readers come from that ns so the
   wire shape stays single-sourced.

   Prototype honesty: there is no blocking wait and no locking. `await-response`
   reads the response stream from cursor 0 and throws if the matching id has
   not been written yet — in-process, the caller is expected to have served the
   request first (serve-once! is synchronous)."
  (:require
    [dao.stream :as ds]
    [dao.stream.apply :as apply]
    [dao.stream.ringbuffer]))


(defn- empty-descriptor
  "Unbounded ringbuffer descriptor for one side of a pair."
  []
  {:type :ringbuffer :capacity nil})


(defn make-pair
  "Create a request/response stream pair as plain data.

   Returns {:request <stream> :response <stream>} where both streams are open
   ringbuffers. The endpoint descriptor is built with
   dao.stream.apply/make-endpoint and then realized with dao.stream/open!."
  []
  (let [endpoint (apply/make-endpoint (empty-descriptor) (empty-descriptor))]
    {:request (ds/open! (apply/endpoint-request endpoint))
     :response (ds/open! (apply/endpoint-response endpoint))}))


;; =============================================================================
;; Stream walking (non-destructive, cursor from 0)
;; =============================================================================

(defn- collect
  "Read every value currently on `stream` using a dao.stream.apply reader
   (next-request or next-response). Stops at :blocked / :end / :daostream/gap.
   Returns the vector of valid payload maps in stream order."
  [reader stream]
  (loop [cursor {:position 0} acc []]
    (let [r (reader stream cursor)]
      (if (map? r)
        (recur (:cursor r) (conj acc (:ok r)))
        acc))))


(defn- requests-on
  "All request maps currently on the pair's request stream (validated by
   dao.stream.apply/next-request, so each satisfies request?)."
  [pair]
  (vec (filter apply/request? (collect apply/next-request (:request pair)))))


(defn- responses-on
  "All response maps currently on the pair's response stream (validated by
   dao.stream.apply/next-response, so each satisfies response?)."
  [pair]
  (vec (filter apply/response? (collect apply/next-response (:response pair)))))


;; =============================================================================
;; Argument encoding
;;
;; dao.stream.apply/request requires :dao.stream.apply/args to be a vector,
;; while an op's args are data and may be a map or a vector. Maps (and nil)
;; travel as a single-element vector and are unwrapped on the callee side, so
;; the handler sees the args exactly as the sender passed them. A vector arg is
;; carried verbatim.
;; =============================================================================

(defn- encode-args
  [args]
  (if (vector? args) args [args]))


(defn- decode-args
  "Inverse of encode-args. A one-element vector holding a map is a wrapped map
   arg; anything else is the args vector as sent."
  [args]
  (if (and (vector? args) (= 1 (count args)) (map? (first args)))
    (first args)
    args))


;; =============================================================================
;; Caller side
;; =============================================================================

(defn- next-request-id
  "Fresh opaque id for the next request on this pair. Derived from the number
   of requests already on the request stream: append-only, so ids are unique
   without any mutable counter."
  [pair]
  (keyword "sbx.api" (str "req-" (count (requests-on pair)))))


(defn send-request!
  "Append one op request to the pair's request stream.

   op   - keyword naming the operation
   args - map or vector of arguments (plain data)

   Returns the request id (a keyword); the response for this request will carry
   the same id. Throws via dao.stream.apply/request if op is not a keyword."
  [pair op args]
  (let [id (next-request-id pair)]
    (apply/put-request! (:request pair) id op (encode-args args))
    id))


(defn await-response
  "Return the response value whose id matches `request-id`.

   Reads the response stream from cursor 0 (non-destructive, other cursors are
   unaffected) and returns dao.stream.apply/response-value of the matching
   response. Throws ex-info if no response with that id is on the stream yet."
  [pair request-id]
  (let [match (first (filter #(= request-id (apply/response-id %))
                             (responses-on pair)))]
    (when-not match
      (throw (ex-info "No dao.sandbox.api response for request id"
                      {:request-id request-id
                       :answered (mapv apply/response-id (responses-on pair))})))
    (apply/response-value match)))


;; =============================================================================
;; Callee side
;; =============================================================================

(defn- assert-handler-result
  [op result]
  (when-not (and (vector? result) (= 2 (count result)))
    (throw (ex-info "dao.sandbox.api handler must return [state' result]"
                    {:op op :returned result})))
  result)


(defn serve-once!
  "Serve the next unserved request: read it, run handler, append its response.

   handler - (fn [state op args] -> [state' result]); args is the args data the
             caller passed (map or vector)
   state   - caller-provided state, threaded through the handler

   A request counts as served once a response with its id exists on the
   response stream, so sequential calls advance naturally (cursor is derived
   from the streams, not stored in mutable state).

   Returns state'. When no request is pending (the stream is :blocked or :end),
   returns state unchanged and appends nothing. A handler that throws aborts
   the call without appending a response; the request stays pending."
  [pair handler state]
  (let [answered (set (map apply/response-id (responses-on pair)))
        pending (first (remove #(contains? answered (apply/request-id %))
                               (requests-on pair)))]
    (if-not pending
      state
      (let [op (apply/request-op pending)
            args (decode-args (apply/request-args pending))
            [state' result] (assert-handler-result op (handler state op args))]
        (apply/put-response! (:response pair)
                             (apply/response-id pending)   ; response id == request id
                             result)
        state'))))
