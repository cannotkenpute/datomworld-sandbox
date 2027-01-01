(ns dao.sandbox.contracts
  "Resource contracts offered by a datom-sandbox-node provider.

  A contract is plain data:

      {:id :name :description :address :issuedAt :expiresAt :expiresInMs
       :cpuCores :storageMb :memoryMb :timeoutMs}

  The provider node auto-generates its catalogue from its own resources and
  serves it at

      GET <provider>/api/sandbox/contracts      (list + catalogue address)
      GET <provider>/api/sandbox/contracts/<id>

  Each contract carries an `:address` (content address of its settled terms)
  and an `:expiresAt` epoch-ms instant — the offer is time-bound, so a
  consumer must re-read the catalogue once it lapses (DAOLEASE-v0.2 §05/§07).

  The IDE lets the user pick one. Nothing here is a stored counter — the
  catalogue is data, the pick is data, and the numbers flow into the session
  as ordinary request values (DAOLEASE-v0.2 §09)."
  (:require [clojure.string :as str]
            [clojure.data.json :as json]
            [org.httpkit.client :as http]))

;; The built-in catalogue: what the IDE shows when no provider answers. The
;; node generates these same tiers from the host's cores/RAM/disk, so the
;; defaults are the conservative floor, not a hard-coded truth.
(def default-contracts
  [{:id "nano" :name "Nano" :description "Scratch sandbox: 16 MiB disk, 64 MiB RAM, 2 s turn"
    :cpuCores 1 :storageMb 16 :memoryMb 64 :timeoutMs 2000 :expiresInMs 300000}
   {:id "small" :name "Small" :description "Default sandbox: 64 MiB disk, 192 MiB RAM, 3 s turn"
    :cpuCores 1 :storageMb 64 :memoryMb 192 :timeoutMs 3000 :expiresInMs 600000}
   {:id "medium" :name "Medium" :description "Standard sandbox: 256 MiB disk, 512 MiB RAM, 5 s turn"
    :cpuCores 2 :storageMb 256 :memoryMb 512 :timeoutMs 5000 :expiresInMs 1800000}
   {:id "large" :name "Large" :description "Heavy sandbox: 512 MiB disk, 1 GiB RAM, 10 s turn"
    :cpuCores 4 :storageMb 512 :memoryMb 1024 :timeoutMs 10000 :expiresInMs 3600000}
   {:id "max" :name "Max" :description "Largest sandbox: 1 GiB disk, 2 GiB RAM, 30 s turn"
    :cpuCores 4 :storageMb 1024 :memoryMb 2048 :timeoutMs 30000 :expiresInMs 14400000}])

(defn provider-urls
  "The provider base URLs from DAO_SANDBOX_PROVIDER — one URL or a
  comma/space-separated list (each trailing / dropped). Vector, possibly []."
  []
  (let [v (System/getenv "DAO_SANDBOX_PROVIDER")]
    (if (str/blank? v)
      []
      (->> (str/split (str/trim v) #"[,\s]+")
           (remove str/blank?)
           (mapv #(str/replace % #"/+$" ""))))))

(defn provider-url
  "The first provider base URL, or nil (kept for the single-provider callers)."
  []
  (first (provider-urls)))

(defn- http-url?
  "True for an absolute http(s) URL; the provider is not an arbitrary scheme."
  [s]
  (or (str/starts-with? s "http://") (str/starts-with? s "https://")))

(defn- fetch-json
  "GET `url` as JSON. Returns the parsed body or nil on any failure/timeout."
  [url]
  (when (and (string? url) (http-url? url))
    (try
      (let [resp (deref (http/get url {:timeout-s 1500}))
            body (:body resp)]
        (when (and (= 200 (:status resp)) (string? body))
          (json/read-str body :key-fn keyword)))
      (catch Throwable _ nil))))

(defn- valid-contract?
  "A contract must carry an id and numeric resource terms within the
  sandbox's bounds; anything else is dropped from the catalogue."
  [c]
  (let [n (fn [k lo hi] (let [v (get c k)] (and (number? v) (<= lo v hi))))]
    (and (map? c)
         (string? (:id c)) (not (str/blank? (:id c)))
         (n :cpuCores 1 4)
         (n :storageMb 16 4096)
         (n :memoryMb 32 65536)
         (n :timeoutMs 100 120000))))

(defn- normalise
  "Fill in the offer envelope for a contract: issuedAt/expiresAt (epoch ms)
  and expiresInMs. A provider contract already carries them; the built-in
  defaults get a window starting now."
  [c now]
  (let [issued (long (or (:issuedAt c) now))
        window (long (or (:expiresInMs c) (:ttlMs c) 600000))
        expires (long (or (:expiresAt c) (+ issued window)))]
    {:id (:id c)
     :name (or (:name c) (:id c))
     :description (or (:description c) "")
     :address (or (:address c) "")
     :issuedAt issued
     :expiresAt expires
     :expiresInMs window
     :cpuCores (long (:cpuCores c))
     :storageMb (long (:storageMb c))
     :memoryMb (long (:memoryMb c))
     :timeoutMs (long (:timeoutMs c))}))

(defn fetch-provider-contracts
  "The providers' live catalogues, merged: {:contracts [...] :address ...} or
  nil when no provider answers. When several providers are configured each
  contract id is prefixed with the node label (\"mercury/medium\") so picks
  stay unambiguous; a single provider keeps the bare ids. Never throws."
  []
  (let [urls (provider-urls)]
    (when (seq urls)
      (let [now (System/currentTimeMillis)
            fetch (fn [base]
                    (let [body (fetch-json (str base "/api/sandbox/contracts"))
                          cs (:contracts body)
                          info (when (sequential? cs) (fetch-json (str base "/api/sandbox/providers")))
                          label (or (some-> info :providers first :label) nil)]
                      (when (sequential? cs)
                        {:base base :body body :cs cs :label label})))
            all (vec (remove nil? (map fetch urls)))
            multi? (> (count all) 1)
            contracts (vec (mapcat (fn [{:keys [cs label]}]
                                     (for [c (filter valid-contract? cs)]
                                       (let [n (normalise c now)]
                                         (if (and multi? label)
                                           (assoc n :id (str label "/" (:id n))
                                                    :name (str (:name n) " · " label))
                                           n))))
                                   all))]
        (when (seq all)
          {:contracts contracts
           :address (some :address (map :body all))})))))

;; ---------------------------------------------------------------------------
;; Provider nodes
;; ---------------------------------------------------------------------------

(defn fetch-provider-info
  "The provider nodes' reports at GET <base>/api/sandbox/providers, merged into
  one vector of provider maps (:node_id :label :version :host :capacity
  :contracts :address). nil when no provider answers. Never throws (fetch-json
  folds every failure — connect refused, timeout, non-200, bad JSON — into nil)."
  []
  (let [urls (provider-urls)]
    (when (seq urls)
      (let [ps (mapcat (fn [base]
                         (let [body (fetch-json (str base "/api/sandbox/providers"))
                               v (or (:providers body)
                                     (when (sequential? body) body))]
                           (filter map? v)))
                       urls)]
        (when (seq ps)
          (vec ps))))))

(defn- provider-node
  "Keep one provider node as plain data. `p` came through `json/read-str` with
  keyword keys, so its :capacity and :contracts are whatever JSON maps the
  node sent; those pass through untouched. The provider case is a proxy: the
  body must keep node_id,label,version,host,capacity,contracts,address,
  generatedAt, all of them read by the providers view."
  [p now]
  (let [cap (:capacity p)
        cs (:contracts p)]
    {:node_id (or (:node_id p) (:nodeId p) (:id p))
     :label (or (:label p) (:name p) (:node_id p) (:nodeId p) (:id p))
     :version (or (:version p) "")
     :host (or (:host p) (:hostname p) "")
     :capacity (if (map? cap) cap {})
     :contracts (if (sequential? cs) (vec cs) [])
     :address (:address p)
     :generatedAt (or (:generatedAt p) (:generated_at p) now)}))

(defn providers
  "What the resource-providers view shows:
  {:source provider|default :providers [...]}.

  A provider node announces its own report at GET <base>/api/sandbox/providers;
  when none answers, the built-in catalogue is described as ONE local provider
  so the view still renders something true — its capacity is the ceiling the
  built-in tiers reach (max cores, max memory, sum of the disk grants), not a
  claim about the host. Never throws."
  []
  (let [now (System/currentTimeMillis)]
    (if-let [ps (fetch-provider-info)]
      {:source "provider"
       :providers (mapv #(provider-node % now) ps)}
      {:source "default"
       :providers [{:node_id "local"
                    :label "local (built-in contracts)"
                    :version ""
                    :host ""
                    :capacity {:cpuCores (apply max (map :cpuCores default-contracts))
                               :memoryMb (apply max (map :memoryMb default-contracts))
                               :diskFreeMb (reduce + (map :storageMb default-contracts))}
                    :contracts (vec (map #(normalise % now) default-contracts))
                    :address nil}]})))

(defn normalise-contract
  "Public view of the contract envelope: fill in issuedAt/expiresAt and
  expiresInMs for `c`, starting its window at `now` (epoch ms, default now).
  Callers that need a whole offer (contracts default) get all twelve keys."
  ([c] (normalise-contract c (System/currentTimeMillis)))
  ([c now] (normalise c now)))

(defn catalogue
  "What the IDE should offer: the provider's catalogue when reachable, else
  the built-in one. Returns {:source provider|default :contracts [...]
  :address <catalogue address or nil>}."
  []
  (if-let [p (fetch-provider-contracts)]
    (assoc p :source "provider")
    {:source "default"
     :address nil
     :contracts (let [now (System/currentTimeMillis)]
                  (vec (map #(normalise % now) default-contracts)))}))

(defn find-contract
  "The catalogue entry with this id (case-insensitive), or nil. Lives on the
  catalogue the IDE actually shows: provider first, then default."
  [id]
  (when-not (str/blank? (str id))
    (let [k (str/lower-case (str id))
          pick (fn [cs] (some #(when (= k (str/lower-case (:id %))) %) cs))]
      (or (pick (:contracts (catalogue)))
          (let [now (System/currentTimeMillis)]
            (pick (map #(normalise % now) default-contracts)))))))

(defn expired?
  "True when this contract's offer window has passed at `now` (epoch ms)."
  ([c] (expired? c (System/currentTimeMillis)))
  ([c now]
   (let [exp (:expiresAt c)]
     (and (number? exp) (>= (long now) (long exp))))))

(defn terms
  "Session opts derived from a contract: exactly the request data the
  runtime already accepts. Unknown keys are ignored by the service."
  [c]
  (when c
    (select-keys c [:cpuCores :storageMb :memoryMb :timeoutMs])))
