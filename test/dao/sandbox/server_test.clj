(ns dao.sandbox.server-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.server :as server])
  (:import
    (java.net ServerSocket)))


(defn- free-port
  "Grab an ephemeral port on 127.0.0.1 and release it for the listener."
  []
  (with-open [s (ServerSocket. 0 (int 1) (java.net.InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort s)))


(defn- echo-handler
  [state op args]
  [state {:echo/op op :echo/args args}])


(deftest echo-round-trip-test
  (testing "start server, connect client, round-trip an echo op, stop"
    (let [port (free-port)
          srv (server/start! {:port port :handler echo-handler :state {:n 0}})]
      (try
        (is (= port (:server/port srv)))
        (is (= (str "ws://127.0.0.1:" port) (:server/url srv)))
        (let [client (server/connect! (str "ws://127.0.0.1:" port))]
          (is (= {:echo/op :echo :echo/args [1 "two" :three]}
                 (server/call client :echo [1 "two" :three])))
          ;; a second call on the same client still lines up on request ids
          (is (= {:echo/op :echo :echo/args []}
                 (server/call client :echo [])))
          (is (= {:echo/op :echo :echo/args [nil true {"k" [1 2]}]}
                 (server/call client :echo [nil true {"k" [1 2]}]))))
        (is (= :stopped (server/stop! srv)))
        (finally
          (server/stop! srv))))))

(deftest stateful-handler-test
  (testing "handler threads state through calls and exceptions become error responses"
    (let [port (free-port)
          handler (fn [state op args]
                    (case op
                      :inc (let [n (+ (long (or (:n state) 0))
                                      (long (or (first args) 1)))]
                             [(assoc state :n n) n])
                      :get [state (:n state 0)]
                      (throw (ex-info (str "unknown op " op) {:op op}))))
          srv (server/start! {:port port :handler handler :state {:n 0}})]
      (try
        (let [client (server/connect! (str "ws://127.0.0.1:" port))]
          (is (= 1 (server/call client :inc [])))
          (is (= 5 (server/call client :inc [4])))
          (is (= 5 (server/call client :get [])))
          (is (= 5 (:n @(:server/state srv))))
          (let [err (server/call client :nope [])]
            (is (= :error (:status err)))
            (is (re-find #"unknown op :nope" (:error err)))))
        ;; state survives the client going away
        (let [client2 (server/connect! (str "ws://127.0.0.1:" port))]
          (is (= 5 (server/call client2 :get []))))
        (finally
          (server/stop! srv))))))

(deftest authorize-denies-before-the-handler-test
  (testing "optional data-driven :authorize policy denies without touching state"
    (let [port (free-port)
          handler (fn [state op args]
                    [state {:echo/op op :echo/args args}])
          authorize (fn [_state op args]
                      ;; policy as data: a token carried in args must match
                      (when (not= "shibi-ok" (:token (first args)))
                        (str "denied op " op ": missing :sandbox/eval")))
          srv (server/start! {:port port :handler handler
                              :state {:n 0} :authorize authorize})]
      (try
        (let [client (server/connect! (str "ws://127.0.0.1:" port))
              denied (server/call client :echo [{:token "nope"}])
              allowed (server/call client :echo [{:token "shibi-ok"}])]
          (is (= :error (:status denied)))
          (is (re-find #"denied op :echo" (:error denied)))
          (is (= {:echo/op :echo :echo/args [{:token "shibi-ok"}]} allowed))
          (is (= {:n 0} @(:server/state srv))))
        (finally
          (server/stop! srv))))))

(deftest stop-releases-the-port-test
  (testing "stop! frees the listener so a new server can bind the same port"
    (let [port (free-port)
          srv1 (server/start! {:port port :handler echo-handler :state {}})]
      (is (= :stopped (server/stop! srv1)))
      (let [srv2 (server/start! {:port port :handler echo-handler :state {}})]
        (try
          (let [client (server/connect! (str "ws://127.0.0.1:" port))]
            (is (= {:echo/op :ping :echo/args ["again"]}
                   (server/call client :ping ["again"]))))
          (finally
            (server/stop! srv2)))))))
