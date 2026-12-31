(ns dao.sandbox.providers-test
  "Tests for the /api/providers proxy: dao.sandbox.contracts/providers, the
   default (no DAO_SANDBOX_PROVIDER) single-local-provider shape, and the
   contract envelope `normalise-contract` produces (eleven keys: id, name,
   description, address, issuedAt, expiresAt, expiresInMs, cpuCores,
   storageMb, memoryMb, timeoutMs — the same shape each contract in the
   docstring lists).

   DAO_SANDBOX_PROVIDER is unset in the test env, so `default-provider-shape`
   and `default-provider-contracts` exercise the built-in branch. The provider
   branch is exercised in a child JVM (contracts/provider-url reads System/getenv
   at call time, so the variable has to be set before the JVM starts): the test
   runs a stub node on an ephemeral loopback port and checks the passthrough."
  (:require
    [clojure.data.json :as json]
    [clojure.java.shell :as sh]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.contracts :as contracts]
    [org.httpkit.server :as http]))

(def ^:private contract-keys
  "Every key a contract envelope carries — the offer the IDE renders."
  #{:id :name :description :address :issuedAt :expiresAt :expiresInMs
    :cpuCores :storageMb :memoryMb :timeoutMs})

(def ^:private provider-keys
  "The provider node keys passed through to /api/providers."
  #{:node_id :label :version :host :capacity :contracts :address :generatedAt})

(def ^:private stub-provider
  "One provider node as a node announces it at /api/sandbox/providers."
  {"node_id" "node-1" "label" "Node One" "version" "0.2.0" "host" "10.0.0.5:8193"
   "capacity" {"cpuCores" 8 "memoryMb" 8192 "diskFreeMb" 40000
              "loadAvg" [0.1 0.2 0.3] "uptimeSec" 3600
              "platform" "linux" "hostname" "node-1.local"}
   "contracts" [{"id" "nano" "name" "Nano" "description" "d" "address" "addr-1"
                 "issuedAt" 1 "expiresAt" 2 "expiresInMs" 1000
                 "cpuCores" 1 "storageMb" 16 "memoryMb" 64 "timeoutMs" 2000}]
   "address" "node-addr"})

(defn- with-stub-provider
  "Run `f` while a stub node answers GET /api/sandbox/providers on an
   ephemeral loopback port. `f` is handed the base URL."
  [f]
  (let [srv (http/run-server
              (fn [req]
                (if (= "/api/sandbox/providers" (:uri req))
                  {:status 200
                   :headers {"Content-Type" "application/json"}
                   :body (json/write-str {"address" "cat-addr"
                                          "generatedAt" 1700000000000
                                          "providers" [stub-provider]})}
                  {:status 404 :body ""}))
              {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    (try
      (f (str "http://127.0.0.1:" (http/server-port srv)))
      (finally (http/server-stop! srv {:timeout 200})))))

(deftest default-provider-shape
  (testing "with no provider configured the built-in catalogue is one local provider"
    (is (nil? (contracts/provider-url))
        "DAO_SANDBOX_PROVIDER must be unset for this test")
    (let [{:keys [source providers]} (contracts/providers)
          p (first providers)]
      (is (= "default" source))
      (is (= 1 (count providers)) "exactly one provider")
      (is (= "local" (:node_id p)))
      (is (string? (:label p)))
      (is (= #{:cpuCores :memoryMb :diskFreeMb} (set (keys (:capacity p))))
          "capacity keys present")
      (is (every? #(and (number? %) (pos? %)) (vals (:capacity p)))
          "capacity numbers are positive")
      (is (nil? (:address p)))
      (is (= 5 (count (:contracts p))) "the five built-in tiers")
      (is (= 5 (count contracts/default-contracts))))))

(deftest default-provider-contracts
  (testing "every built-in contract normalises to a filled envelope"
    (let [{:keys [providers]} (contracts/providers)]
      (doseq [c (:contracts (first providers))]
        (is (string? (:address c)) (str "address on " (:id c)))
        (is (number? (:expiresAt c)) (str "expiresAt on " (:id c)))
        (is (> (long (:expiresAt c)) (long (:issuedAt c)))
            (str "expiresAt after issuedAt on " (:id c)))
        (is (= contract-keys (set (keys c)))
            (str "the full envelope on " (:id c)))))))

(deftest normalise-contract-fills-envelope
  (testing "a bare fake contract map normalises to the whole envelope"
    (let [now 1700000000000
          c (contracts/normalise-contract {:id "fake" :cpuCores 2 :storageMb 128
                                           :memoryMb 256 :timeoutMs 4000}
                                          now)]
      (is (= contract-keys (set (keys c))))
      (is (= 11 (count c)) "eleven keys: name, description and address are filled")
      (is (= "fake" (:id c)))
      (is (= "fake" (:name c)) "name defaults to the id")
      (is (= "" (:description c)))
      (is (= "" (:address c)) "address filled, never nil")
      (is (= now (:issuedAt c)))
      (is (= (+ now 600000) (:expiresAt c)) "expiresAt = issuedAt + window")
      (is (= 600000 (:expiresInMs c)) "default window is 10 minutes")
      (is (= 2 (:cpuCores c)))
      (is (= 128 (:storageMb c)))
      (is (= 256 (:memoryMb c)))
      (is (= 4000 (:timeoutMs c))))))

(deftest normalise-contract-keeps-provider-terms
  (testing "a provider contract's own window and address survive"
    (let [c (contracts/normalise-contract
              {:id "small" :name "Small" :description "desc" :address "addr.1"
               :issuedAt 1000 :expiresAt 2000 :expiresInMs 1000
               :cpuCores 1 :storageMb 64 :memoryMb 192 :timeoutMs 3000}
              99999999)]
      (is (= "addr.1" (:address c)))
      (is (= 1000 (:issuedAt c)))
      (is (= 2000 (:expiresAt c)))
      (is (= 1000 (:expiresInMs c)))
      (is (= contract-keys (set (keys c)))))))

(deftest provider-node-keeps-the-passthrough-keys
  (testing "a parsed node report yields every key the view reads"
    (let [p (#'contracts/provider-node
              {:node_id "n1" :label "L" :version "1.0" :host "h:1"
               :capacity {:cpuCores 4} :contracts [] :address "a" :generatedAt 7}
              99)]
      (is (= provider-keys (set (keys p))))
      (is (= "n1" (:node_id p)))
      (is (= "L" (:label p)))
      (is (= "1.0" (:version p)))
      (is (= "h:1" (:host p)))
      (is (= {:cpuCores 4} (:capacity p)))
      (is (vector? (:contracts p)))
      (is (= "a" (:address p)))
      (is (= 7 (:generatedAt p)))
      (is (= 99 (:generatedAt (#'contracts/provider-node {:node_id "n1"} 99)))
          "generatedAt defaults to now when the node omits it"))))

(def ^:private child-code
  "(require '[dao.sandbox.contracts :as c] '[clojure.data.json :as json])
   (println (json/write-str (c/providers)))")

(deftest provider-branch-passes-the-node-through
  (testing "a reachable provider's report is the source and keeps every key"
    (with-stub-provider
      (fn [base]
        (let [{:keys [exit out err]}
              (sh/sh "clojure" "-M" "-e" child-code
                     :env (assoc (into {} (System/getenv))
                                 "DAO_SANDBOX_PROVIDER" base))
              body (json/read-str (->> (str/split-lines (str out))
                                       (remove str/blank?)
                                       last)
                                  :key-fn keyword)
              p (first (:providers body))
              c (first (:contracts p))]
          (is (= 0 exit) (str "child JVM failed: " err))
          (is (= "provider" (:source body)) "the provider answered")
          (is (= 1 (count (:providers body))))
          (is (= provider-keys (set (keys p))) "every passthrough key")
          (is (= "node-1" (:node_id p)))
          (is (= "Node One" (:label p)))
          (is (= "0.2.0" (:version p)))
          (is (= "10.0.0.5:8193" (:host p)))
          (is (= 8 (get-in p [:capacity :cpuCores])) "capacity passes through")
          (is (= 8192 (get-in p [:capacity :memoryMb])))
          (is (= 40000 (get-in p [:capacity :diskFreeMb])))
          (is (= "node-addr" (:address p)))
          (is (number? (:generatedAt p)) "generatedAt is always present")
          (is (= "nano" (:id c)) "the node's contract passes through")
          (is (= "addr-1" (:address c)))
          (is (= 2 (:expiresAt c))))))))
