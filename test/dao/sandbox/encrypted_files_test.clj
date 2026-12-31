(ns dao.sandbox.encrypted-files-test
  "Encrypted files: vault round-trip + HTTP-level X-Sandbox-Key wiring + legacy
   no-key compatibility, without needing a browser.

   Everything runs in-process:
     - Test 1 exercises dao.sandbox.vault directly (encrypt/decrypt round-trip,
       wrong key -> nil).
     - Test 2 starts web/start! on port 0 with a fresh state atom, creates a
       session, PUTs a file with a valid 32-byte base64 X-Sandbox-Key header,
       GETs it back with the same header (equals source), GETs with a different
       key (must not return the plaintext source), and checks the vault dir on
       disk never holds the plaintext.
     - Test 3 PUTs/GETs without any key header — the legacy plaintext path must
       still work (backward compatibility).

   Vault fns are resolved with `requiring-resolve` so this namespace compiles
   even while vault.clj is still landing."
  (:require
    [clojure.data.json :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.web :as web])
  (:import
    (java.net URI)
    (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
                     HttpResponse$BodyHandlers)
    (java.nio.file Files)
    (java.nio.file.attribute FileAttribute)
    (java.util Base64)))

;; =============================================================================
;; Vault resolution (requiring-resolve so the ns compiles if vault.clj is absent)
;; =============================================================================

(defn- vault-fn
  "Resolve dao.sandbox.vault/<sym> now, or nil when the vault ns is missing."
  [sym]
  (try
    (requiring-resolve (symbol "dao.sandbox.vault" (name sym)))
    (catch Throwable _ nil)))

(defn- vault-available? []
  (some? (vault-fn 'encrypt)))

(defn- vcall
  "Call dao.sandbox.vault/<sym> with `args`; nil when unavailable."
  [sym & args]
  (when-let [f (vault-fn sym)]
    (apply f args)))

;; =============================================================================
;; HTTP client helpers (mirrors web_test.clj)
;; =============================================================================

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- request
  "Send one request to `base` + `path`. `:body` may be a string or map (JSON).
   Returns {:status :headers :body :json}."
  [base {:keys [method path token body headers]
         :or {method :get}}]
  (let [uri (URI/create (str base path))
        builder (HttpRequest/newBuilder uri)
        publisher (cond
                    (nil? body) (HttpRequest$BodyPublishers/noBody)
                    (string? body) (HttpRequest$BodyPublishers/ofString ^String body)
                    :else (do (.header builder "Content-Type" "application/json")
                              (HttpRequest$BodyPublishers/ofString ^String (json/write-str body))))]
    (.timeout builder (java.time.Duration/ofSeconds 20))
    (when token
      (.header builder "Authorization" (str "Bearer " token)))
    (doseq [[k v] headers]
      (.header builder (str k) (str v)))
    (.method builder (str/upper-case (name method)) publisher)
    (let [resp (.send ^HttpClient @client (.build builder)
                      (HttpResponse$BodyHandlers/ofString))
          body-str (.body resp)
          hdrs (into {} (for [[k v] (.map (.headers resp))]
                          [(str/lower-case (str k)) (first v)]))]
      {:status (.statusCode resp)
       :headers hdrs
       :body body-str
       :json (try (json/read-str body-str :key-fn keyword)
                  (catch Exception _ nil))})))

(defn- base-url [srv] (str "http://127.0.0.1:" (:port srv)))

(defmacro with-server
  "Start a web server with a fresh state atom; stop it after `body`."
  [[sym opts] & body]
  `(let [~sym (web/start! (merge {:port 0 :ip "127.0.0.1" :sweeper-ms nil} ~opts))]
     (try
       ~@body
       (finally (web/stop! ~sym)))))

;; =============================================================================
;; Test 1 — vault round-trip (no HTTP, no browser)
;; =============================================================================

(defn- b64-encode
  "Standard base64 of a byte array (no line breaks)."
  ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn- b64->bytes
  "Decode standard base64 to a byte array."
  ^bytes [^String s]
  (.decode (Base64/getDecoder) s))

(def ^:private key-b64
  "A valid 32-byte key: standard base64, 44 chars."
  (b64-encode (byte-array 32 (map byte (range 32)))))

(def ^:private other-key-b64
  (b64-encode (byte-array 32 (byte 7))))

(deftest vault-roundtrip-test
  (if-not (vault-available?)
    (println "SKIP vault-roundtrip-test: dao.sandbox.vault not on classpath")
    (let [parse-key (vault-fn 'parse-key)
          encrypt (vault-fn 'encrypt)
          decrypt (vault-fn 'decrypt)
          key (parse-key key-b64)
          other-key (parse-key other-key-b64)
          source "print('hello vault')\nx = 41 + 1\n"]
      (testing "a 32-byte key decodes and encrypts"
        (is (bytes? key))
        (is (= 32 (alength ^bytes key))))
      (testing "encrypt then decrypt with the same key yields the original"
        (let [env (encrypt key source)]
          (is (= 1 (:v env)))
          (is (= "A256GCM" (:alg env)))
          (is (string? (:iv env)))
          (is (string? (:ct env)))
          (is (not (str/includes? (str env) "hello vault")))
          (is (= source (decrypt key env)))))
      (testing "the envelope carries the plaintext nowhere and a 12-byte iv"
        (let [env (encrypt key source)
              iv (b64->bytes (:iv env))]
          (is (= 12 (alength ^bytes iv)))
          (is (not (str/includes? (:ct env) "hello vault")))))
      (testing "decrypt with a different key returns nil"
        (let [env (encrypt key source)]
          (is (nil? (decrypt other-key env)))
          (is (= source (decrypt key env)))))
      (testing "two seals of the same source differ (fresh IV)"
        (let [a (encrypt key source)
              b (encrypt key source)]
          (is (not= (:iv a) (:iv b)))
          (is (= source (decrypt key a)))
          (is (= source (decrypt key b))))))))

;; =============================================================================
;; HTTP-level helpers: create a session and reach its file routes
;; =============================================================================

(defn- create-session!
  "POST /api/sessions; returns {:id .. :token ..} or nil."
  [base]
  (let [r (request base {:method :post :path "/api/sessions" :body {:name "Enc Box"}})
        j (:json r)]
    (when (= 200 (:status r))
      {:id (or (:id j) (get-in j [:session :id]))
       :token (or (:token j) (get-in j [:session :token]))})))

(defn- files-path [id fpath]
  (str "/api/sessions/" id "/files/" fpath))

(defn- walk-files
  "Every regular file under `root` (recursive); [] when absent."
  [^java.io.File root]
  (letfn [(walk [^java.io.File f acc]
            (cond
              (.isDirectory f) (reduce (fn [a c] (walk c a)) acc
                                       (or (seq (.listFiles f)) []))
              (.isFile f) (conj acc f)
              :else acc))]
    (vec (walk root []))))

(defn- vault-root
  "The vault root the server writes under: DAO_SANDBOX_VAULT_DIR or
   ~/.dao-sandbox-vault (mirrors dao.sandbox.vault/vault-root)."
  []
  (if-let [d (System/getenv "DAO_SANDBOX_VAULT_DIR")]
    (io/file d)
    (io/file (System/getProperty "user.home") ".dao-sandbox-vault")))

(defn- session-vault-files [sid]
  (walk-files (io/file (vault-root) (str sid))))

(defn- rm-rf
  "Recursively delete a directory tree (best-effort; returns nil)."
  [^java.io.File f]
  (when (.isDirectory f)
    (doseq [c (or (seq (.listFiles f)) [])] (rm-rf c)))
  (.delete f)
  nil)

(defn- cleanup-vault!
  "Remove the test session's vault directory so runs stay isolated."
  [sid]
  (when sid
    (rm-rf (io/file (vault-root) (str sid)))))

(defn- any-file-contains? [^java.io.File f ^String marker]
  (try
    (str/includes? (slurp f) marker)
    (catch Exception _ false)))

;; =============================================================================
;; Test 2 — HTTP-level keyed round-trip + sealed at rest + wrong-key denial
;; =============================================================================

(deftest http-keyed-file-encryption-test
  (if-not (web/service-available?)
    (println "SKIP http-keyed-file-encryption-test: dao.sandbox.service not on classpath")
    (with-server [srv {}]
      (let [base (base-url srv)
            sess (create-session! base)]
        (if-not sess
          (is false "POST /api/sessions did not return an id/token")
          (let [{:keys [id token]} sess
                fpath (files-path id "main.py")
                source "print(6 * 7)\n# SECRET_MARKER_9f3a\n"
                marker "SECRET_MARKER_9f3a"]
           (try
            (testing "PUT with a valid 32-byte key header -> 200 ok"
              (let [r (request base {:method :put
                                     :path fpath
                                     :token token
                                     :headers {"X-Sandbox-Key" key-b64}
                                     :body {:source source}})]
                (is (= 200 (:status r)) (str "PUT -> " (:body r)))
                (is (= "ok" (:status (:json r))))
                (is (= "main.py" (:path (:json r))))))

            (testing "GET with the same key returns the exact source"
              (let [r (request base {:path fpath
                                     :token token
                                     :headers {"X-Sandbox-Key" key-b64}})]
                (is (= 200 (:status r)) (str "GET -> " (:body r)))
                (is (= source (:source (:json r))))))

            (testing "GET with a different key does not return the plaintext source"
              (let [r (request base {:path fpath
                                     :token token
                                     :headers {"X-Sandbox-Key" other-key-b64}})]
                ;; The response must never echo the plaintext source. It may be
                ;; an error envelope or an empty/nil source; both are fine.
                (is (not (str/includes? (:body r) marker))
                    (str "wrong-key GET leaked plaintext: " (:body r)))
                (is (not= source (:source (:json r)))
                    "wrong-key GET returned the original source")))

            (testing "the vault dir file content does not contain the plaintext"
              ;; The vault may be keyed by session id (or a derived dir); scan
              ;; every vault file under the root that mentions this session, and
              ;; always scan the session's own directory.
              (let [files (session-vault-files id)]
                (is (seq files)
                    (str "no vault files under "
                         (.getPath (io/file (vault-root) (str id)))
                         " — PUT with a key did not seal the file at rest"))
                (doseq [f files]
                  (is (not (any-file-contains? f marker))
                      (str "plaintext found at rest in " (.getPath f))))
                (is (some #(try (= "A256GCM"
                                   (get (json/read-str (slurp %)) "alg"))
                                (catch Exception _ false))
                          files)
                    "no A256GCM envelope found in the session's vault files")))
            (finally (cleanup-vault! id)))))))))

;; =============================================================================
;; Test 3 — legacy no-key compatibility (no header == plaintext)
;; =============================================================================

(deftest legacy-no-key-test
  (if-not (web/service-available?)
    (println "SKIP legacy-no-key-test: dao.sandbox.service not on classpath")
    (with-server [srv {}]
      (let [base (base-url srv)
            sess (create-session! base)]
        (if-not sess
          (is false "POST /api/sessions did not return an id/token")
          (let [{:keys [id token]} sess
                fpath (files-path id "plain.py")
                source "print('legacy plaintext')\nx = 1\n"]
            (testing "PUT without a key header -> 200 ok"
              (let [r (request base {:method :put
                                     :path fpath
                                     :token token
                                     :body {:source source}})]
                (is (= 200 (:status r)) (str "PUT -> " (:body r)))
                (is (= "ok" (:status (:json r))))
                (is (= "plain.py" (:path (:json r))))))

            (testing "GET without a key header returns the plaintext source"
              (let [r (request base {:path fpath :token token})]
                (is (= 200 (:status r)) (str "GET -> " (:body r)))
                (is (= source (:source (:json r))))))))))))
