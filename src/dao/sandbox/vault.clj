(ns dao.sandbox.vault
  "User files sealed at rest on the node under a key only the browser holds.

  Layout (see docs/ENCRYPTED_FILES.md):

    $DAO_SANDBOX_VAULT_DIR/<session-id>/<sha256(hex path)>.enc
    $DAO_SANDBOX_VAULT_DIR/<session-id>/index.json

  A `.enc` file is a JSON envelope

    {\"v\": 1, \"alg\": \"A256GCM\", \"iv\": \"<b64 12B>\", \"ct\": \"<b64 ct+tag>\"}

  sealed with AES-GCM; `iv` is 12 fresh SecureRandom bytes on every seal, so two
  encryptions of the same plaintext differ. `index.json` is bookkeeping only —
  `{\"path\": {\"enc\": true, \"file\": \"<hash>.enc\", \"sha256\": \"<hex>\", ...}}`
  — the content of a file is only ever read from its envelope.

  The key never lives here: callers pass the 32 key bytes decoded from the
  `X-Sandbox-Key` header (`parse-key`). With no key (`nil`) the module keeps the
  legacy plaintext behaviour: `write-file!` stores the source as JSON
  `{\"path\": ..., \"plain\": ...}` and `read-file` returns either kind.

  Every public function takes an optional trailing `dir` (the vault root); when
  omitted `vault-root` resolves it from `DAO_SANDBOX_VAULT_DIR`, then
  `~/.dao-sandbox-vault`. Nothing here logs a key or a plaintext."
  (:require
    [clojure.data.json :as json]
    [clojure.java.io :as io]
    [clojure.string :as str])
  (:import
    (java.io File)
    (java.nio.charset StandardCharsets)
    (java.nio.file Files StandardCopyOption)
    (java.security MessageDigest SecureRandom)
    (java.util Base64)
    (javax.crypto Cipher)
    (javax.crypto.spec GCMParameterSpec SecretKeySpec)))

;; ---------------------------------------------------------------------------
;; Tunables / constants

(def ^:private envelope-version 1)
(def ^:private envelope-alg "A256GCM")
(def ^:private key-bytes-count 32)
(def ^:private iv-bytes-count 12)
(def ^:private gcm-tag-bits 128)
(def ^:private index-name "index.json")
(def ^:private default-root-name ".dao-sandbox-vault")

;; One SecureRandom for the life of the process; thread-safe.
(def ^:private rng (SecureRandom.))

;; ---------------------------------------------------------------------------
;; Root resolution

(defn- env
  "Value of env var `k`, or nil when unset or blank."
  [k]
  (let [v (System/getenv k)]
    (when-not (str/blank? v) (str/trim v))))

(defn vault-root
  "The vault root directory: `DAO_SANDBOX_VAULT_DIR` when set, else
  `~/.dao-sandbox-vault`. Returned as a File; the directory is not created."
  []
  (if-let [d (env "DAO_SANDBOX_VAULT_DIR")]
    (io/file d)
    (io/file (System/getProperty "user.home") default-root-name)))

(defn session-dir
  "Directory holding the vault of session `sid`, under `dir` (default
  `vault-root`). A blank or traversal-shaped `sid` is rejected (throws
  `IllegalArgumentException`): `sid` becomes a path segment."
  [sid & [dir]]
  (let [sid (some-> sid str)]
    (when-not (and sid
                   (not (str/blank? sid))
                   (not (str/includes? sid ".."))
                   (not (str/starts-with? sid "/"))
                   (not (re-find #"[\x00-\x1f\\]" sid)))
      (throw (IllegalArgumentException. "invalid session id")))
    (io/file (or dir (vault-root)) sid)))

;; ---------------------------------------------------------------------------
;; Base64 / hashing

(defn- b64-decode
  "Decode `s` as standard or url-safe base64 (padding optional, whitespace
  ignored). Returns a byte[] or nil; never throws."
  [s]
  (when (string? s)
    (let [clean (-> s (str/replace #"\s+" ""))]
      (when (seq clean)
        (try
          (let [b (if (or (str/includes? clean "-") (str/includes? clean "_"))
                    (Base64/getUrlDecoder)
                    (Base64/getDecoder))
                padded (let [m (mod (count clean) 4)]
                         (if (zero? m) clean (str clean (subs "==" 0 (- 4 m)))))]
            (.decode ^java.util.Base64$Decoder b padded))
          (catch Exception _ nil))))))

(defn- b64-encode [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn- sha256-bytes
  "SHA-256 of `s` (UTF-8) as a byte array."
  [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.digest md (.getBytes (or s "") StandardCharsets/UTF_8))))

(defn- sha256-hex [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (sha256-bytes s))))

(defn- storage-name
  "`<sha256(hex path)>.enc` — the path is hashed so the vault does not leak it."
  [path]
  (str (sha256-hex (str path)) ".enc"))

;; ---------------------------------------------------------------------------
;; Key handling

(defn parse-key
  "Decode an `X-Sandbox-Key` header value to a 32-byte AES-256 key, or nil when
  `header` is not valid base64 (standard or url-safe, whitespace ignored)
  decoding to exactly 32 bytes. Never throws."
  [header]
  (try
    (let [bs (b64-decode header)]
      (when (and bs (= (alength ^bytes bs) key-bytes-count))
        bs))
    (catch Throwable _ nil)))

(defn- valid-key? [k]
  (try
    (and (bytes? k) (= (alength ^bytes k) key-bytes-count))
    (catch Throwable _ false)))

;; ---------------------------------------------------------------------------
;; AES-GCM envelope

(defn- field
  "Read `k` (a keyword like :v) from a map keyed by either keywords or strings."
  [m k]
  (if (contains? m k) (get m k) (get m (name k))))

(defn sealed?
  "True when `envelope` has the shape of a sealed entry: a map with
  v 1, alg \"A256GCM\", and string iv/ct. Works on both the in-memory keyword
  envelope made by `encrypt` and a string-keyed one read back from JSON."
  [envelope]
  (boolean
   (and (map? envelope)
        (= envelope-version (field envelope :v))
        (= envelope-alg (field envelope :alg))
        (string? (field envelope :iv))
        (string? (field envelope :ct)))))

(defn encrypt
  "Seal `plaintext-str` under `key-bytes` (32 bytes): fresh 12-byte IV, AES-GCM
  with a 128-bit tag. Returns the envelope map
  `{:v 1 :alg \"A256GCM\" :iv <b64> :ct <b64 ct+tag>}`. Throws on a bad key —
  callers check with `parse-key` first."
  [key-bytes plaintext-str]
  (when-not (valid-key? key-bytes)
    (throw (IllegalArgumentException. "encrypt requires a 32-byte key")))
  (let [iv (byte-array iv-bytes-count)]
    (.nextBytes ^SecureRandom rng iv)
    (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
          key (SecretKeySpec. ^bytes key-bytes "AES")
          spec (GCMParameterSpec. gcm-tag-bits iv)]
      (.init cipher Cipher/ENCRYPT_MODE key spec)
      (let [ct (.doFinal cipher (.getBytes (str (or plaintext-str ""))
                                           StandardCharsets/UTF_8))]
        {:v envelope-version
         :alg envelope-alg
         :iv (b64-encode iv)
         :ct (b64-encode ct)}))))

(defn decrypt
  "Open `envelope-map` with `key-bytes` and return the plaintext string, or nil
  on any failure (wrong key, tampered ciphertext, malformed envelope, bad
  key). Never throws. Accepts keyword- or string-keyed envelopes."
  [key-bytes envelope-map]
  (try
    (when (and (valid-key? key-bytes) (sealed? envelope-map))
      (let [iv (b64-decode (field envelope-map :iv))
            ct (b64-decode (field envelope-map :ct))]
        (when (and iv (= (alength ^bytes iv) iv-bytes-count)
                   ct (pos? (alength ^bytes ct)))
          (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
                key (SecretKeySpec. ^bytes key-bytes "AES")
                spec (GCMParameterSpec. gcm-tag-bits ^bytes iv)]
            (.init cipher Cipher/DECRYPT_MODE key spec)
            (String. (.doFinal cipher ^bytes ct) StandardCharsets/UTF_8)))))
    (catch Throwable _ nil)))

;; ---------------------------------------------------------------------------
;; Path safety

(defn safe-path?
  "True when `p` is a safe relative vault path: non-blank string, no leading
  `/`, no `..`, no backslash, no control characters, no empty/`.`/`..` segment."
  [p]
  (boolean
   (and (string? p)
        (not (str/blank? p))
        (not (str/starts-with? p "/"))
        (not (str/includes? p ".."))
        (not (re-find #"[\x00-\x1f\\]" p))
        (every? (fn [seg] (and (seq seg) (not= seg ".") (not= seg "..")))
                (str/split p #"/")))))

;; ---------------------------------------------------------------------------
;; Index / disk helpers

(defn- index-file [sdir]
  (io/file sdir index-name))

(defn- read-index
  "The parsed index map of `sdir` (path -> entry map), or {} when absent or
  unreadable. Never throws."
  [sdir]
  (let [f (index-file sdir)]
    (try
      (when (.isFile f)
        (let [m (json/read-str (slurp f))]
          (if (map? m) m {})))
      (catch Throwable _ {}))))

(defn- write-atomic!
  "Write `content` to `target` via a sibling temp file + atomic rename, so a
  reader (or a restart) never sees a half-written file."
  [target ^String content]
  (let [parent (.getParentFile (io/file target))]
    (when parent (.mkdirs parent))
    (let [tmp (File/createTempFile ".vault-" ".tmp" parent)]
      (try
        (spit tmp content)
        (try
          (Files/move (.toPath tmp) (.toPath (io/file target))
                      (into-array [StandardCopyOption/ATOMIC_MOVE
                                   StandardCopyOption/REPLACE_EXISTING]))
          (catch Exception _
            (Files/move (.toPath tmp) (.toPath (io/file target))
                        (into-array [StandardCopyOption/REPLACE_EXISTING]))))
        (finally
          (when (.exists tmp) (.delete tmp)))))))

(defn- write-index! [sdir index]
  (write-atomic! (index-file sdir) (json/write-str index)))

(defn- entry-file
  "The `.enc` (or legacy plain) file for `path` in `sdir`, from the index row
  when present, else derived from the hashed path."
  [sdir index path]
  (let [row (get index (str path))
        fname (or (:file row) (storage-name path))]
    (io/file sdir fname)))

;; ---------------------------------------------------------------------------
;; Public file operations

(defn write-file!
  "Write `plaintext` for `path` in session `sid`'s vault under `dir` (default
  `vault-root`).

  With `key-bytes` (32 bytes) the content is sealed as an AES-GCM envelope
  JSON at `<sha256(path)>.enc` and the index records `{:enc true :file ...}`;
  no plaintext is written to disk. With `key-bytes` nil the content is stored
  as plaintext JSON `{\"path\": .., \"plain\": ..}` (legacy compatibility).

  `index.json` is updated atomically. Returns `{:path path :sealed true}` or
  `{:path path :sealed false}`. Throws `IllegalArgumentException` on an unsafe
  path or sid."
  [sid path plaintext key-bytes & [dir]]
  (let [path (str path)]
    (when-not (safe-path? path)
      (throw (IllegalArgumentException. "invalid vault path")))
    (let [sdir (session-dir sid dir)
          _ (.mkdirs sdir)
          index (read-index sdir)
          old (get index path)
          old-file (when old (entry-file sdir index path))
          fname (storage-name path)
          target (io/file sdir fname)
          sealed (boolean (valid-key? key-bytes))
          body (if sealed
                 (json/write-str (encrypt key-bytes (str (or plaintext ""))))
                 (json/write-str {"path" path
                                  "plain" (str (or plaintext ""))}))
          bytes-written (count (.getBytes ^String body StandardCharsets/UTF_8))]
      (write-atomic! target body)
      ;; A path has one current content: drop a previous file if the name changed.
      (when (and old-file (not= (.getName ^File old-file) fname))
        (try (.delete ^File old-file) (catch Throwable _ nil)))
      (let [row (cond-> {:enc sealed
                         :file fname
                         :v envelope-version
                         :sha256 (sha256-hex (str (or plaintext "")))
                         :size bytes-written}
                  (not sealed) (assoc :sealed false))]
        (write-index! sdir (assoc index path row))
        {:path path :sealed sealed}))))

(defn read-file
  "Plaintext of `path` in session `sid`'s vault under `dir` (default
  `vault-root`), or nil when the file is missing or cannot be opened.

  A sealed entry decrypts only with the matching `key-bytes`; a tampered,
  wrong-key or keyless read of a sealed entry is nil (never a plaintext
  fallback). A legacy plaintext entry is returned with or without a key."
  [sid path key-bytes & [dir]]
  (let [path (str path)]
    (when-not (safe-path? path)
      (throw (IllegalArgumentException. "invalid vault path")))
    (try
      (let [sdir (session-dir sid dir)
            index (read-index sdir)
            f (entry-file sdir index path)]
        (when (.isFile f)
          (let [env (json/read-str (slurp f))
                row (get index path)]
            (cond
              (sealed? env) (decrypt key-bytes env)
              ;; plaintext entry: string under "plain" (or the whole body)
              (and (map? env) (contains? env "plain") (string? (get env "plain")))
              (get env "plain")
              (string? env) env
              :else nil))))
      (catch Throwable _ nil))))

(defn list-paths
  "Vector of the paths stored in session `sid`'s vault under `dir` (default
  `vault-root`), sorted for stable output. Survives a restart: read from
  `index.json`, falling back to the `.enc` files on disk if the index is
  absent (the hashed file names cannot be reversed, so a missing index yields
  [] for sealed entries)."
  [sid & [dir]]
  (try
    (let [sdir (session-dir sid dir)
          index (read-index sdir)]
      (vec (sort (keys index))))
    (catch Throwable _ [])))

(defn delete-file!
  "Remove `path` from session `sid`'s vault (the `.enc`/legacy file and its
  index row) under `dir` (default `vault-root`). Returns true when the path
  was present in the index or an envelope file was removed, else false."
  [sid path & [dir]]
  (let [path (str path)]
    (when-not (safe-path? path)
      (throw (IllegalArgumentException. "invalid vault path")))
    (try
      (let [sdir (session-dir sid dir)
            index (read-index sdir)
            row (get index path)
            f (entry-file sdir index path)
            had-row (contains? index path)
            removed (when (.isFile f) (.delete ^File f))
            fname (storage-name path)
            f2 (io/file sdir fname)
            removed2 (when (.isFile f2) (.delete f2))]
        (when had-row
          (write-index! sdir (dissoc index path)))
        (boolean (or had-row removed removed2)))
      (catch Exception _ false))))

(defn- delete-tree!
  "Recursively delete a directory tree (best effort). Returns true when the
  directory is gone afterwards."
  [^File f]
  (try
    (when (.isDirectory f)
      (doseq [c (seq (.listFiles f))] (delete-tree! c)))
    (.delete f)
    (not (.exists f))
    (catch Throwable _ false)))

(defn purge-session!
  "Delete the ENTIRE vault of session `sid` under `dir` (default `vault-root`):
  every sealed file and the index. Used by a user who wants their host-side
  files gone. Returns true when the session dir no longer exists."
  [sid & [dir]]
  (try
    (let [sdir (session-dir sid dir)]
      (delete-tree! sdir))
    (catch Throwable _ false)))
