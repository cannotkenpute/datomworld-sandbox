(ns dao.sandbox.serve
  "LAN-facing entry point for the sandbox prototype.

   Starts the dao.sandbox.server WebSocket boundary on 0.0.0.0 and exposes a
   small op vocabulary over it (create / put-file / eval / snapshot / list ...)
   so a peer on the local network can drive sandboxes.

   Usage:  clojure -M:serve [port]        (default port 7890)
   URL:    ws://<lan-ip>:<port>

   PROTOTYPE NOTE: there is no auth on this endpoint by design (Shibi is wired
   into the runtime, not into this transport). Bind only on a trusted LAN."
  (:require
    [clojure.string :as str]
    [dao.sandbox.runtime :as rt]
    [dao.sandbox.server :as srv])
  (:gen-class))


;; ---------------------------------------------------------------------------
;; value sanitizing: engines hold closures with big :datoms vectors

(defn- safe-value
  "Turn a VM value into something small and printable. Closures are summarized."
  [v]
  (cond
    (nil? v) nil
    (string? v) v
    (number? v) v
    (boolean? v) v
    (keyword? v) v
    (and (map? v) (= :closure (:type v)))
    {:type "closure" :params (mapv str (:params v))}
    (map? v) (into {} (map (fn [[k x]] [k (safe-value x)])) (take 20 v))
    (vector? v) (mapv safe-value (take 20 v))
    (seq? v) (mapv safe-value (take 20 v))
    :else (try (str v) (catch Throwable _ "<value>"))))

(defn- safe-result
  [r]
  {:status (name (:status r))
   :value (safe-value (:value r))
   :error (:error r)
   :output (:output r)})


;; ---------------------------------------------------------------------------
;; op handler

(defn- argmap
  "dao.stream.apply args are a vector; ops here take one map. Accept either."
  [args]
  (if (and (vector? args) (map? (first args)))
    (first args)
    (if (map? args) args {})))

(defn handle
  "Server handler: (fn [state op args] -> [state' result])."
  [state op raw-args]
  (let [sandboxes (:sandboxes state)
        args (argmap raw-args)]
    (case op
      :ping
      [state {:pong true :service "dao.sandbox" :time (System/currentTimeMillis)}]

      :sandbox/list
      [state {:sandboxes (vec (keys sandboxes))}]

      :sandbox/create
      (let [name (or (:name args) (str "sbx-" (:created 0)))
            s (rt/create {:name name :owner (or (:owner args) "lan")})]
        (assoc-in state [:sandboxes name] s)
        [(update (assoc-in state [:sandboxes name] s) :created (fnil inc 0))
         {:name name :status "open"}])

      :sandbox/put-file
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s
          [state {:status :error :error (str "no sandbox " name)}]
          (let [s' (rt/put-file s (or (:path args) "main.py") (str (:source args)))]
            [(assoc-in state [:sandboxes name] s') {:status "ok" :path (:path args)}])))

      :sandbox/eval
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s
          [state {:status :error :error (str "no sandbox " name)}]
          (let [[s' res] (rt/eval-expr s (str (:expr args)))]
            [(assoc-in state [:sandboxes name] s')
             (assoc (safe-result res) :expr (:expr args))])))

      :sandbox/output
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s [state {:status :error :error (str "no sandbox " name)}]
                  [state {:status "ok" :output (rt/output s)}]))

      :sandbox/functions
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s [state {:status :error :error (str "no sandbox " name)}]
                  [state {:status "ok" :functions (safe-value (rt/functions s))}]))

      :sandbox/snapshot
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s [state {:status :error :error (str "no sandbox " name)}]
                  (let [[s' res] (rt/snapshot! s)]
                    [(assoc-in state [:sandboxes name] s')
                     {:status "ok" :snapshot/hash (:snapshot/hash res)}])))

      :sandbox/close
      (let [name (:name args)
            s (get sandboxes name)]
        (if-not s [state {:status :error :error (str "no sandbox " name)}]
                  (let [s' (rt/close s)]
                    [(assoc-in state [:sandboxes name] s') {:status "closed"}])))

      ;; default
      [state {:status :error :error (str "unknown op " op)}])))


;; ---------------------------------------------------------------------------
;; main

(defn lan-ip
  "Best-effort LAN IPv4 address of this host. Prefers the real Wi-Fi/Ethernet
   interface (wl*, en*, eth*) and skips container bridges, tailscale and AP VIFs."
  []
  (let [skip? (fn [^java.net.NetworkInterface ni]
                (let [n (.getName ni)]
                  (or (.isLoopback ni)
                      (.isVirtual ni)
                      (str/starts-with? n "br-")
                      (str/starts-with? n "veth")
                      (str/starts-with? n "docker")
                      (str/starts-with? n "virbr")
                      (str/starts-with? n "lxc")
                      (str/starts-with? n "tailscale")
                      (str/starts-with? n "tun")
                      (str/starts-with? n "ap")
                      (str/starts-with? n "zt"))))
        phys? (fn [^java.net.NetworkInterface ni]
                (let [n (.getName ni)]
                  (or (str/starts-with? n "wl")
                      (str/starts-with? n "en")
                      (str/starts-with? n "eth"))))
        candidates (for [^java.net.NetworkInterface ni (enumeration-seq
                                                        (java.net.NetworkInterface/getNetworkInterfaces))
                         :when (and (.isUp ni) (not (skip? ni)))
                         ^java.net.InetAddress a (enumeration-seq (.getInetAddresses ni))
                         :when (and (instance? java.net.Inet4Address a)
                                    (.isSiteLocalAddress a))]
                     [(.getHostAddress a) (phys? ni)])]
    (or (ffirst (filter second candidates))
        (ffirst candidates)
        "127.0.0.1")))

(defn serve!
  [& [port]]
  (let [port (int (or port 7890))
        srv (srv/start! {:port port :handler handle :state {:sandboxes {} :created 0}})]
    (println "dao.sandbox server listening")
    (println (str "  local link: ws://127.0.0.1:" port))
    (println (str "  LAN link:   ws://" (lan-ip) ":" port))
    srv))

(defn -main
  [& args]
  (let [port (some-> (first args) Integer/parseInt)]
    (serve! port)
    ;; keep the JVM alive
    @(promise)))
