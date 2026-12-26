(ns dao.sandbox.jing
  "DaoJing: content-addressed, immutable, deduping store on disk.

  Layout: <dir>/segments/<sha256-hex>  (hex without the \"sha256:\" prefix).
  Public hashes carry the prefix; same bytes -> same hash -> written once.
  This is a plain local-filesystem blob store, not a distributed store."
  (:require [clojure.string :as str])
  (:import (java.io File FileNotFoundException)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files FileAlreadyExistsException Path Paths StandardCopyOption)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)))

(def ^:private hash-prefix "sha256:")
(def ^:private hex-pattern #"[0-9a-f]{64}")

(defn- hex-of
  "Lowercase 64-char hex encoding of a byte array."
  ^String [^bytes bs]
  (let [sb (StringBuilder.)]
    (doseq [b bs]
      (.append sb (format "%02x" (bit-and (int b) 0xff))))
    (.toString sb)))

(defn- to-bytes
  "Coerce String (UTF-8) or byte[] to byte[]."
  ^bytes [x]
  (cond
    (bytes? x) x
    (string? x) (.getBytes ^String x StandardCharsets/UTF_8)
    :else (throw (IllegalArgumentException. "jing: expected byte[] or String"))))

(defn- digest ^bytes [^bytes bs]
  (.digest (MessageDigest/getInstance "SHA-256") bs))

(defn- digest-hash [^bytes bs]
  (str hash-prefix (hex-of (digest bs))))

(defn- bare-hex
  "Strip the \"sha256:\" prefix if present. Returns nil if not a valid hex digest."
  [hash]
  (let [h (cond
            (keyword? hash) (name hash)
            (string? hash) hash
            :else nil)
        h (if (and h (str/starts-with? h hash-prefix))
            (subs h (count hash-prefix))
            h)]
    (when (and h (re-matches hex-pattern h))
      h)))

(defn- segments-dir ^Path [store]
  (.resolve ^Path (Paths/get ^String (:dir store) (make-array String 0)) "segments"))

(defn- segment-path ^Path [store hash]
  (when-let [hex (bare-hex hash)]
    (.resolve (segments-dir store) hex)))

(defn- abs-dir ^String [dir]
  (str (.normalize (.toAbsolutePath (Paths/get ^String (str dir) (make-array String 0))))))

(defn create
  "Create (or open) a DaoJing store rooted at `dir`. Creates the directory tree
  as needed. Returns {:dir \"/abs/path\"}."
  [dir]
  (let [d (Paths/get (abs-dir dir) (make-array String 0))]
    (Files/createDirectories (.resolve d "segments") (make-array FileAttribute 0))
    {:dir (str d)}))

(defn- write-once!
  "Write bytes to `target` only if it does not already exist. Idempotent."
  [^Path target ^bytes bs]
  (when-not (Files/exists target (make-array java.nio.file.LinkOption 0))
    (let [parent (.getParent target)
          tmp (Files/createTempFile parent ".jing-" ".tmp" (make-array FileAttribute 0))]
      (try
        (Files/write tmp bs (make-array java.nio.file.OpenOption 0))
        (try
          (Files/move tmp target
                      (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE]))
          (catch FileAlreadyExistsException _ nil))
        (finally
          (Files/deleteIfExists tmp))))))

(defn put!
  "Store `bytes-or-string` (byte[] or String, UTF-8 for String). Returns
  {:hash \"sha256:<64hex>\" :size n}. Idempotent: identical bytes are written once."
  [store bytes-or-string]
  (let [bs (to-bytes bytes-or-string)
        h (digest-hash bs)
        p (segment-path store h)]
    (write-once! p bs)
    {:hash h :size (alength bs)}))

(defn- read-segment [store hash]
  (when-let [^Path p (segment-path store hash)]
    (when (Files/isRegularFile p (make-array java.nio.file.LinkOption 0))
      (Files/readAllBytes p))))

(defn get-bytes
  "Return the stored byte[] for `hash`, or nil if absent/invalid."
  [store hash]
  (read-segment store hash))

(defn get-string
  "Return the stored content decoded as UTF-8, or nil if absent/invalid."
  [store hash]
  (when-let [bs (read-segment store hash)]
    (String. ^bytes bs StandardCharsets/UTF_8)))

(defn exists?
  "True if `hash` is present in the store."
  [store hash]
  (if-let [^Path p (segment-path store hash)]
    (Files/isRegularFile p (make-array java.nio.file.LinkOption 0))
    false))

(defn list-hashes
  "All hashes present, each with the \"sha256:\" prefix, sorted."
  [store]
  (let [^Path seg (segments-dir store)]
    (if-not (Files/isDirectory seg (make-array java.nio.file.LinkOption 0))
      []
      (with-open [s (Files/list seg)]
        (->> (.toList s)
             (filter #(Files/isRegularFile ^Path % (make-array java.nio.file.LinkOption 0)))
             (map #(str (.getFileName ^Path %)))
             (filter #(re-matches hex-pattern %))
             (sort)
             (mapv #(str hash-prefix %)))))))

(defn manifest
  "Content index of the store: {:version 1 :segments {hash {:size n}}}."
  [store]
  {:version 1
   :segments (into (sorted-map)
                   (for [h (list-hashes store)
                         :let [p (segment-path store h)]
                         :when (and p (Files/isRegularFile ^Path p (make-array java.nio.file.LinkOption 0)))]
                     [h {:size (Files/size ^Path p)}]))})
