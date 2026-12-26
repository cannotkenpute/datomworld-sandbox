(ns dao.sandbox.server
  "Module 11 — WebSocket boundary for the sandbox (JVM Clojure only).

   The public surface is intentionally tiny (see docs/CONTRACT.md §3.11):

     (start! {:port p :handler handler :state state}) -> server
     (stop! server)                                   -> :stopped
     (connect! \"ws://host:port\")                       -> client
     (call client op args)                            -> response value

   `handler` has the dao.sandbox.api shape:
     (fn [state op args] -> [state' result])

   FRAMING (choice, documented per the task):
   We do NOT invent a custom op/args frame. Frames on the wire are exactly
   `dao.stream.apply` maps — a request `{:dao.stream.apply/id :dao.stream.apply/op
   :dao.stream.apply/args}` and a response `{:dao.stream.apply/id
   :dao.stream.apply/value}` — carried as transit-encoded text frames by
   `dao.stream.ws` (http-kit server / Java 11 WebSocket client; encoding is
   owned by dao.stream.ws). That way the wire shape is the same data the
   transport-agnostic `dao.sandbox.api` module speaks, and this namespace is a
   pure adapter over the stream:

     inbound frame -> (handler @state op args) -> [state' result] -> outbound frame

   Each WebSocket connection gets ONE `dao.stream.ws` WebSocketStream, which is
   symmetric: puts from one side appear on the peer's read side (cursor reads).
   The server runs a small polling read loop per connection (ringbuffers return
   :blocked instead of blocking); the client does a polling read of the response
   for the matching request id.

   Honesty about limits (prototype): no OS isolation, no TLS (plain ws://), no
   backpressure, polling loops at ~5 ms, and a per-connection set of seen
   request ids that is never pruned (request ids are per-client monotonic so it
   only grows with the number of calls). The seen-set exists because
   dao.stream.ws/link's connect handshake (sync-request/sync-response) can
   re-deliver a datom that was also sent as a :datom/put, which would otherwise
   run a stateful handler twice for one request; the duplicate is skipped by id.

   DATOM.WORLD AXIOMS this module is bound by (see final report):
     (1) Everything is a stream — the only I/O here is the dao.stream.ws
         WebSocketStream: reads via `ds/next`+cursor, writes via `ds/put!`, and
         nothing else touches the socket.
     (3) Reading never consumes — both sides read with explicit cursor maps and
         never call drain-one!, so readers/cursors stay independent.
     (5) State is plain serializable data — server state starts as the :state
         value the caller supplies and every handler result is plain data
         (transit-encoded); it can be inspected/moved as data. The atoms in the
         server/client maps are handles, not domain state.
     (6) No ambient authority — the boundary itself grants nothing: no hidden
         flag, no implicit identity. The optional :authorize policy (a value
         passed to start!, typically a Shibi check over a token carried as data
         in `args`) is consulted per request before the handler runs; deny ->
         error response `{:status :error :error <reason>}` with state untouched.
         When :authorize is nil the transport simply forwards op/args to the
         handler, where capability checks (dao.sandbox.shibi) belong.

   State is the one atom in the server map (`:server/state`), shared by all
   connections and serialized under a lock; the client handle holds atoms for its
   id counter / read cursor. Nothing else mutates in place."
  (:require
    [dao.stream :as ds]
    [dao.stream.apply :as da]
    [dao.stream.link :as link]
    [dao.stream.ws :as ws])
  (:import
    (java.net InetSocketAddress Socket URI)
    (java.net.http HttpClient WebSocket WebSocket$Builder WebSocket$Listener)
    (java.util.concurrent CompletableFuture TimeUnit)))


;; =============================================================================
;; Tunables
;; =============================================================================

(def ^:private poll-interval-ms 5)

(def ^:private default-call-timeout-ms 5000)

(def ^:private default-connect-timeout-ms 3000)


;; =============================================================================
;; Server side
;; =============================================================================

(defn- default-handler
  "Echo handler used when start! is called without :handler (convenience only)."
  [state op args]
  [state {:op op :args args}])


(defn- serve-request
  "Run the handler for one request frame under the shared state lock and return
   the response frame keyed by the request id. `authorize` (optional, data-driven
   policy fn of [state op args]) is asked first; a truthy result is a denial
   reason and the handler is not run. Handler exceptions become an error-valued
   response ({:status :error :error \"...\"}) instead of killing the connection."
  [handler authorize state-atom request]
  (let [id (da/request-id request)
        op (da/request-op request)
        args (da/request-args request)]
    (try
      (da/response
        id
        (locking state-atom
          (let [denial (when authorize (authorize @state-atom op args))]
            (if denial
              {:status :error :error (str denial)}
              (let [[state' result] (handler @state-atom op args)]
                (reset! state-atom state')
                result)))))
      (catch Throwable t
        (da/response id {:status :error
                         :error (str (.getName (class t)) ": " (.getMessage t))})))))


(defn- put-frame!
  "Append one response frame to the connection stream; ignore a closed peer."
  [stream frame]
  (try
    (ds/put! stream frame)
    (catch Throwable _ nil)))


(defn- serve-connection!
  "Read loop for one connection: cursor-read request frames from the peer and
   write response frames back. Exits on :end, a gap, an exception, or when the
   server sets the stopping flag."
  [stream handler authorize state-atom stopping?]
  (let [seen-ids (atom #{})]
    (try
      (loop [cursor {:position 0}]
        (when-not @stopping?
          (let [r (ds/next stream cursor)]
            (cond
              (map? r)
              (let [frame (:ok r)]
                (when (da/request? frame)
                  (let [id (da/request-id frame)]
                    (when-not (contains? @seen-ids id)
                      (swap! seen-ids conj id)
                      (put-frame! stream
                                  (serve-request handler authorize state-atom frame)))))
                (recur (:cursor r)))

              (= r :end) nil
              (= r :daostream/gap) nil

              :else
              (do (Thread/sleep (long poll-interval-ms)) (recur cursor))))))
      (catch Throwable _ nil))))


(defn- start-connection-thread!
  "Start a daemon thread running the per-connection read loop."
  [threads stream handler authorize state-atom stopping?]
  (let [t (Thread. ^Runnable (fn []
                               (serve-connection! stream handler authorize
                                                  state-atom stopping?))
                   (str "dao.sandbox.server-conn-" (System/nanoTime)))]
    (.setDaemon t true)
    (swap! threads conj t)
    (.start t)
    stream))


(defn- tcp-open?
  "True when host:port accepts a TCP connection within timeout-ms."
  [host port timeout-ms]
  (try
    (with-open [^Socket s (Socket.)]
      (.connect s (InetSocketAddress. ^String host (int port)) (int timeout-ms))
      true)
    (catch Throwable _ false)))


(defn- wait-for-tcp
  "Best effort: wait until the listener accepts TCP (bounded by timeout-ms).
   http-kit binds in .start, so this normally succeeds on the first attempt;
   it just removes any ordering doubt before start! returns."
  [host port timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (tcp-open? host port 100) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 10) (recur))))))


(defn start!
  "Start a WebSocket server on :port serving :handler over :state.

   opts: {:port int   ;; 0 picks a free port; the bound port is :server/local-port
          :handler (fn [state op args] -> [state' result])   ;; default: echo
          :state any
          :authorize (fn [state op args] -> nil|denial)}    ;; optional; nil = forward as-is

   Returns a server map (plain data plus the shared state atom) used by stop!.
   Underneath this is dao.stream.ws/listen! (http-kit)."
  [{:keys [port handler state authorize]}]
  (let [port* (int (or port 0))
        handler* (or handler default-handler)
        state-atom (atom state)
        stopping? (atom false)
        threads (atom #{})
        on-connect (fn [stream]
                     (start-connection-thread! threads stream handler* authorize
                                               state-atom stopping?))
        ws-server (ws/listen! port* {:on-connect on-connect})
        ;; http-kit's legacy stop fn carries the actually bound port in metadata.
        local-port (or (:local-port (meta (:stop-fn ws-server))) port*)
        host "127.0.0.1"]
    (wait-for-tcp host local-port default-connect-timeout-ms)
    {:server/type :dao.sandbox.server
     :server/host host
     :server/port port*
     :server/local-port local-port
     :server/url (str "ws://" host ":" local-port)
     :server/handler handler*
     :server/authorize authorize
     :server/state state-atom
     :server/stopping? stopping?
     :server/threads threads
     :server/ws ws-server}))


(defn stop!
  "Stop a server started with start! and close live connections. Idempotent;
   always returns :stopped."
  [server]
  (when server
    (when-let [stopping? (:server/stopping? server)]
      (reset! stopping? true))
    (doseq [stream @(:conns (:server/ws server))]
      (try (ds/close! stream) (catch Throwable _ nil)))
    (when-let [stop-fn (:stop-fn (:server/ws server))]
      (try (stop-fn) (catch Throwable _ nil))))
  :stopped)


;; =============================================================================
;; Client side
;; =============================================================================

(defn- ws-stream
  "Construct a dao.stream.ws WebSocketStream the same way dao.stream.ws does
   internally (a ringbuffer-backed link: local puts go to the peer, peer puts
   show up on our read side as cursors)."
  []
  (let [local (ds/open! {:type :ringbuffer :capacity nil})]
    (ws/->WebSocketStream
      (atom (assoc (link/make-link-state local) :local-sent-pos 0))
      (atom nil))))


(defn- connect-ws-stream!
  "Connect a dao.stream.ws WebSocketStream to url with the JDK WebSocket client.

   NOTE (deviation, reported): upstream `dao.stream.ws/connect!` (JVM branch)
   throws `IllegalArgumentException: No matching method thenAccept` on this JVM —
   it reflectively calls `(.thenAccept build-future (fn [_] nil))` and a Clojure
   fn is not a java.util.function.Consumer. We therefore build the same
   WebSocketStream record and reuse upstream's own (private) link handlers
   on-open!/on-message!/on-close!, wired to a JDK WebSocket$Listener. The
   stream/protocol semantics are upstream's; only the socket callback wiring
   lives here.

   The handshake is awaited (bounded) so connect! fails fast on a dead port
   instead of leaving a silently dead client."
  [url]
  (let [stream (ws-stream)
        on-open! (var-get #'ws/on-open!)
        on-message! (var-get #'ws/on-message!)
        on-close! (var-get #'ws/on-close!)
        ws-ref (atom nil)
        ;; JDK WebSocket rejects concurrent sendText ("Send pending"), so all
        ;; sends go through one lock and wait for the frame to be accepted.
        send-lock (Object.)
        send-fn (fn [msg]
                  (locking send-lock
                    (when-let [^WebSocket ws @ws-ref]
                      (.join (.sendText ws ^String msg true)))))
        ^HttpClient client (HttpClient/newHttpClient)
        listener
        (reify WebSocket$Listener
          (onOpen
            [_ ws]
            (reset! ws-ref ws)
            ;; Send the link's connect-msg (and anything queued locally) right
            ;; away, then allow one inbound frame at a time.
            (on-open! stream send-fn)
            (.request ^WebSocket ws 1))
          (onText
            [_ ws data _last?]
            (on-message! stream (str data))
            (.request ^WebSocket ws 1)
            (CompletableFuture/completedFuture nil))
          (onClose [_ _ws _code _reason]
            (on-close! stream)
            (CompletableFuture/completedFuture nil))
          (onError [_ _ws _err]
            (on-close! stream)))
        ^WebSocket$Builder builder (.newWebSocketBuilder client)
        ^CompletableFuture fut (.buildAsync builder (URI/create url) listener)]
    (try
      (.get fut (long default-connect-timeout-ms) TimeUnit/MILLISECONDS)
      (catch Throwable t
        (on-close! stream)
        (throw (ex-info "dao.sandbox.server/connect!: websocket handshake failed"
                        {:url url :error (.getMessage t)}
                        t))))
    stream))


(defn connect!
  "Connect to a sandbox server at url, e.g. \"ws://127.0.0.1:9000\".
   Returns a client handle for call (a map holding the connection stream and
   its request-id counter / read cursor / lock). Blocks until the WebSocket
   handshake completes (bounded) and throws ex-info if it fails."
  [url]
  (let [stream (connect-ws-stream! url)]
    {:client/type :dao.sandbox.client
     :client/url url
     :client/stream stream
     :client/id (atom 0)
     :client/cursor (atom {:position 0})
     :client/lock (Object.)}))


(defn- await-frame
  "Read frames from the client's response stream until the response matching
   id arrives. Bounded by default-call-timeout-ms; throws ex-info on timeout,
   closed connection, or stream gap."
  [client id op]
  (let [stream (:client/stream client)
        cursor-atom (:client/cursor client)
        deadline (+ (System/currentTimeMillis) default-call-timeout-ms)]
    (loop []
      (let [r (ds/next stream @cursor-atom)]
        (cond
          (map? r)
          (do (reset! cursor-atom (:cursor r))
              (let [frame (:ok r)]
                (if (and (da/response? frame) (= (da/response-id frame) id))
                  (da/response-value frame)
                  (recur))))

          (= r :end)
          (throw (ex-info "dao.sandbox.server/call: connection closed"
                          {:id id :op op}))

          (= r :daostream/gap)
          (throw (ex-info "dao.sandbox.server/call: stream gap"
                          {:id id :op op}))

          :else
          (if (>= (System/currentTimeMillis) deadline)
            (throw (ex-info "dao.sandbox.server/call: timed out waiting for response"
                            {:id id :op op :timeout-ms default-call-timeout-ms}))
            (do (Thread/sleep (long poll-interval-ms)) (recur))))))))


(defn call
  "Send one request `op` (keyword) with `args` (vector) over the websocket and
   block until the matching response arrives. Returns the response value.
   Calls on one client are serialized; mismatched/stale frames are skipped by
   request id."
  [client op args]
  (let [stream (:client/stream client)
        id (swap! (:client/id client) inc)
        request (da/request id op args)]
    (locking (:client/lock client)
      (ds/put! stream request)
      (await-frame client id op))))
