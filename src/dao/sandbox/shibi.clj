(ns dao.sandbox.shibi
  "Shibi — capability tokens as plain data (contract §3.5).

  A token is a plain map:

      {:token/id string
       :token/issuer string
       :token/grantee string
       :token/caps #{kw ...}
       :token/expires-at long|nil
       :token/sig string}

  Prototype-grade crypto, honest about it: the signature is a bare SHA-256 hex
  digest of `(pr-str (dissoc token :token/sig) secret)` — no HMAC, no key
  management, no constant-time guarantees beyond MessageDigest/isEqual. This is
  a seam for the capability check, not a security boundary.

  All functions are pure over plain data. `allows?` takes `now` (epoch ms) as an
  argument; nothing here reads the clock."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util Base64 UUID)))

(def capability-set
  "The capability keywords Shibi knows about in this prototype."
  #{:sandbox/read :sandbox/eval :sandbox/write :sandbox/snapshot :sandbox/lease})

(defn- sha256-hex
  "Lowercase hex SHA-256 of a UTF-8 string."
  [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (->> (.digest md (.getBytes s StandardCharsets/UTF_8))
         (map #(format "%02x" (bit-and (int %) 0xff)))
         (apply str))))

(defn- require-secret!
  [secret]
  (when (nil? secret)
    (throw (ex-info "shibi: secret is required" {:type ::missing-secret})))
  secret)

(defn- sig-input
  "The exact bytes that get hashed: pr-str of the token without :token/sig, then
  the secret."
  [token secret]
  (pr-str (dissoc token :token/sig) secret))

(defn sign
  "Return `token` with :token/sig filled: sha256 hex of
  `(pr-str (dissoc token :token/sig) secret)`. Re-signing replaces an existing
  signature."
  [token secret]
  (require-secret! secret)
  (assoc token :token/sig (sha256-hex (sig-input token secret))))

(defn mint
  "Mint a signed token map from `{:keys [issuer grantee caps secret expires-at]}`.
  `caps` is normalised to a set; `expires-at` is epoch ms or nil (never expires)."
  [{:keys [issuer grantee caps secret expires-at]}]
  (require-secret! secret)
  (sign {:token/id (str "tok-" (UUID/randomUUID))
         :token/issuer issuer
         :token/grantee grantee
         :token/caps (set caps)
         :token/expires-at expires-at}
        secret))

(defn verify
  "True iff `token` is a map carrying a signature that matches `secret`."
  [token secret]
  (boolean
   (and (map? token)
        (string? (:token/sig token))
        (some? secret)
        (let [expected (sig-input token secret)]
          (MessageDigest/isEqual
           (.getBytes ^String (sha256-hex expected) StandardCharsets/UTF_8)
           (.getBytes ^String (:token/sig token) StandardCharsets/UTF_8))))))

(defn allows?
  "True iff the token carries `cap`, carries a signature, and (if it has an
  :token/expires-at) `now` is strictly before that instant.

  Arity 3 is the structural check from the contract (no secret available at
  that call site). Arity 4 additionally verifies the signature against
  `secret` — prefer it whenever the secret is on hand."
  ([token cap now]
   (boolean
    (and (map? token)
         (string? (:token/sig token))
         (contains? (set (:token/caps token)) cap)
         (let [exp (:token/expires-at token)]
           (or (nil? exp) (< now exp))))))
  ([token cap now secret]
   (and (verify token secret)
        (allows? token cap now))))

(defn attenuate
  "Return a re-signed token whose caps are `caps` restricted to the token's
  existing caps — attenuation can only narrow, never widen (caps the token did
  not hold are dropped rather than granted). The input token is untouched."
  [token caps secret]
  (require-secret! secret)
  (let [held    (set (:token/caps token))
        narrowed (set (filter held caps))]
    (sign (assoc token :token/caps narrowed) secret)))

(defn bearer
  "Encode a token as a bearer string: Base64 (standard, no line breaks) of
  UTF-8 `pr-str` — portable enough for stream descriptors."
  [token]
  (.encodeToString (Base64/getEncoder)
                   (.getBytes (pr-str token) StandardCharsets/UTF_8)))

(defn from-bearer
  "Inverse of `bearer`: decode a bearer string back to a token map. Returns nil
  for nil/blank input or anything that does not decode to an EDN map (never
  throws, never evaluates code)."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (try
      (let [text   (String. (.decode (Base64/getDecoder)
                                     ^String (.trim s))
                            StandardCharsets/UTF_8)
            parsed (edn/read-string text)]
        (when (map? parsed) parsed))
      (catch Exception _ nil))))
