(ns dao.sandbox.master
  "Development-only master key.

  A holder of the master key (the private Ed25519 key, entered via
  DAO_SANDBOX_MASTER_KEY) can create sessions that bypass the normal resource
  and tenure limits: the lease never lapses by silence and never hits the
  max-tenure cap.

  This is a DEVELOPMENT backdoor, not a security boundary: the private key is
  read from the environment and never leaves the process. The public key
  identifies the holder; nothing here is durable state. The keypair is
  generated on a machine with `dao.sandbox.master/generate-keypair` — not
  stored here."
  (:require [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyFactory KeyPairGenerator MessageDigest Signature)
           (java.security.spec PKCS8EncodedKeySpec X509EncodedKeySpec)
           (java.util Base64)))

(def ^:private alg "Ed25519")

(defn generate-keypair
  "Generate a fresh Ed25519 keypair. Returns {:public <base64 SPKI>
  :private <base64 PKCS8>} — both plain data, safe to print/serialize."
  []
  (let [kp (.generateKeyPair (KeyPairGenerator/getInstance alg))
        enc (Base64/getEncoder)]
    {:public (.encodeToString enc (.getEncoded (.getPublic kp)))
     :private (.encodeToString enc (.getEncoded (.getPrivate kp)))}))

(defn- ->private-key ^java.security.Key [^String b64]
  (.generatePrivate (KeyFactory/getInstance alg)
                    (PKCS8EncodedKeySpec. (.decode (Base64/getDecoder) b64))))

(defn- ->public-key ^java.security.Key [^String b64]
  (.generatePublic (KeyFactory/getInstance alg)
                   (X509EncodedKeySpec. (.decode (Base64/getDecoder) b64))))

(defn- hex->bytes
  "Lowercase hex string -> byte[]. Malformed input yields nil (never throws)."
  [^String s]
  (try
    (let [n (count s)]
      (when (and (even? n) (pos? n))
        (let [out (byte-array (quot n 2))]
          (dotimes [i (quot n 2)]
            (aset-byte out i (unchecked-byte (Integer/parseInt (subs s (* 2 i) (+ 2 (* 2 i))) 16))))
          out)))
    (catch Throwable _ nil)))

(defn- bytes->hex
  "byte[] -> lowercase hex string."
  [^bytes bs]
  (apply str (map #(format "%02x" (bit-and (int %) 0xff)) bs)))

(defn sign-hex
  "Ed25519 signature over `message` as lowercase hex. `private-b64` is the
  base64 PKCS8 private key."
  [private-b64 message]
  (let [sig (Signature/getInstance alg)]
    (.initSign sig (->private-key private-b64))
    (.update sig (byte-array (.getBytes (str message) "UTF-8")))
    (bytes->hex (.sign sig))))

(defn verify-hex?
  "True iff `sig-hex` is a valid Ed25519 signature over `message` by the
  private half of `public-b64`."
  [public-b64 message sig-hex]
  (try
    (let [sig-bytes (hex->bytes sig-hex)
          sig (Signature/getInstance alg)]
      (when sig-bytes
        (.initVerify sig (->public-key public-b64))
        (.update sig (byte-array (.getBytes (str message) "UTF-8")))
        (.verify sig sig-bytes)))
    (catch Throwable _ false)))

(defn- read-key-material
  "The env value is either the key text itself (base64) or a path to a file
  holding it. Returns the trimmed key text, or nil."
  [v]
  (when-not (str/blank? (str v))
    (let [s (str/trim (str v))
          f (java.io.File. s)]
      (if (and (< (count s) 4096) (.exists f) (.isFile f))
        (str/trim (slurp f))
        s))))

(defn configured-key
  "The private key this process was started with (DAO_SANDBOX_MASTER_KEY), or
  nil when the backdoor is not enabled. A value may also be a path to a file
  holding the key."
  []
  (read-key-material (System/getenv "DAO_SANDBOX_MASTER_KEY")))

(defn enabled?
  "True when a master key is configured."
  []
  (boolean (configured-key)))

(defn matches?
  "True when `private-b64` pairs with `public-b64` (sign+verify round trip)."
  [private-b64 public-b64]
  (try
    (let [msg (str "dao.sandbox.master:" (System/nanoTime))]
      (verify-hex? public-b64 msg (sign-hex private-b64 msg)))
    (catch Throwable _ false)))

(defn unlocked?
  "True when `entered` (the private key a request presents) matches the key
  this process was started with. The two are compared in constant time; a
  blank/nil entry is never unlocked."
  [entered]
  (let [configured (configured-key)]
    (and (string? entered) (not (str/blank? entered))
         (string? configured)
         (MessageDigest/isEqual
          (.getBytes (str/trim entered) StandardCharsets/UTF_8)
          (.getBytes configured StandardCharsets/UTF_8)))))

(defn public-key-of
  "The public key (base64 SPKI) corresponding to `private-b64`: the key is
  proved well-formed by a sign, but Ed25519 public halves cannot be derived
  from PKCS8 alone, so this returns the cached configured public when the
  private key matches it. Returns nil for any other key."
  [private-b64]
  (let [cached (System/getenv "DAO_SANDBOX_MASTER_PUBLIC_KEY")]
    (when (and (not (str/blank? (str cached))) (matches? private-b64 cached))
      (str/trim (str cached)))))
