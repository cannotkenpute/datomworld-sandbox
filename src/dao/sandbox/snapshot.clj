(ns dao.sandbox.snapshot
  "Module 8 — replay-based semantic snapshots stored in DaoJing (contract §3.8).

  A snapshot is NOT a VM image. It is a manifest of what was run:

      {:defs [src …] :expr s :value v :created-at ms}

  serialized as canonical EDN (maps sorted by key, sets sorted) and stored in the
  content-addressed jing store. The snapshot identity is the sha256 of those bytes, so
  the same manifest always hashes to the same value across runs and machines.
  Restoring means replaying the manifest with dao.sandbox.engine; this namespace only
  stores and retrieves the manifest.

  Prototype limits (honest):
  - :value must be EDN-printable (numbers, strings, booleans, nil, keywords, vectors,
    maps, sets). Arbitrary host objects do not survive the round trip.
  - No check that replaying the manifest yields :value — that is the caller's job."
  (:require [clojure.edn :as edn]
            [dao.sandbox.jing :as jing]))

;; ---------------------------------------------------------------------------
;; canonical serialization

(defn- sha256-hex
  "Lower-case hex sha256 of bytes."
  [^bytes bs]
  (let [d (java.security.MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" (bit-and (int %) 0xff)) (.digest d bs)))))

(defn- key-sort
  "Total order over any keys: compare their printed forms. Keeps mixed-type keys and
  stable output regardless of hash-map iteration order."
  [a b]
  (compare (pr-str a) (pr-str b)))

(defn- canonical
  "Recursively normalize x so that pr-str is deterministic: maps become sorted maps,
  sets become sorted sets, other collections become vectors."
  [x]
  (cond
    (map? x) (into (sorted-map-by key-sort)
                   (map (fn [[k v]] [(canonical k) (canonical v)]) x))
    (set? x) (into (sorted-set-by key-sort) (map canonical x))
    (and (sequential? x) (not (string? x))) (vec (map canonical x))
    :else x))

(defn- serialize
  "Deterministic EDN text for a manifest. Sorted keys => stable sha256."
  [m]
  (pr-str (canonical m)))

(defn- deserialize [s]
  (try
    (edn/read-string s)
    (catch Throwable _ nil)))

;; ---------------------------------------------------------------------------
;; public API (contract §3.8)

(defn snapshot!
  "Store a replay manifest in the jing store. Returns
  {:snapshot/hash \"sha256:…\" :snapshot/size n}. Idempotent: the same manifest
  yields the same hash and is written once."
  [store {:keys [defs expr value created-at] :as m}]
  (let [m' (if (map? m) m {})
        manifest {:defs (vec (or defs []))
                  :expr expr
                  :value value
                  :created-at created-at}
        text (serialize manifest)
        {:keys [hash size]} (jing/put! store text)]
    {:snapshot/hash hash
     :snapshot/size size}))

(defn manifest
  "The stored manifest map for hash, or nil when absent/unreadable."
  [store h]
  (when-let [s (jing/get-string store h)]
    (let [m (deserialize s)]
      (when (map? m) m))))

(defn verify
  "True when the stored bytes for h exist and hash to h."
  [store h]
  (boolean
   (when (string? h)
     (when-let [bs (jing/get-bytes store h)]
       (= h (str "sha256:" (sha256-hex bs)))))))

(defn restore
  "Manifest map to replay for a snapshot. Verifies the content hash first; returns nil
  when the snapshot is missing or its bytes do not match the hash."
  [store h]
  (when (verify store h)
    (manifest store h)))
