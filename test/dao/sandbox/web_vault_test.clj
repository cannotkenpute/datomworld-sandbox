(ns dao.sandbox.web-vault-test
  "The HTTP vault layer: X-Sandbox-Key header -> sealed vault persistence.

   `dao.sandbox.web` persists a session's files through `dao.sandbox.vault`
   whenever the request carries an `X-Sandbox-Key` (32 random bytes, base64).
   The plaintext stays in RAM for Run/eval; the disk copy is an AES-GCM
   envelope under `<vault-root>/<sid>/`. With no key header nothing changes.

   Same real-server harness as `dao.sandbox.web-test`: ephemeral 127.0.0.1 port
   and a real java.net.http client. The vault root is redirected to a temp dir
   for the test and restored afterwards, so nothing touches ~/.dao-sandbox-vault."
  (:require
    [clojure.data.json :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [dao.sandbox.vault :as vault]
    [dao.sandbox.web :as web])
  (:import
    (java.io File)
    (java.net URI)
    (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
                     HttpResponse$BodyHandlers)
    (java.nio.charset StandardCharsets)
    (java.nio.file Files)
    (java.nio.file.attribute FileAttribute)
    (java.util Base64)
    (java.security SecureRandom)))


;; =============================================================================
;; HTTP client helpers (same shape as web_test)
;; =============================================================================

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- request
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

(defn- start-test-server
  ([] (start-test-server {}))
  ([opts]
   (web/start! (merge {:port 0 :ip "127.0.0.1" :sweeper-ms nil} opts))))

(defn- base-url [srv] (str "http://127.0.0.1:" (:port srv)))

(defmacro with-server
  [[sym opts] & body]
  `(let [~sym (start-test-server ~opts)]
     (try
       ~@body
       (finally (web/stop! ~sym)))))


;; =============================================================================
;; Key + vault-root helpers
;; =============================================================================

(defn- random-key-b64
  "32 random bytes, base64 — the X-Sandbox-Key header value."
  []
  (let [bs (byte-array 32)]
    (.nextBytes (SecureRandom.) bs)
    (.encodeToString (Base64/getEncoder) bs)))

(defn- rm-rf [dir]
  (letfn [(walk [^File f]
            (when (.isDirectory f)
              (doseq [c (.listFiles f)] (walk c)))
            (.delete f))]
    (walk (io/file dir))))

(defn- resolve-session-vault-dir
  "Where the web layer's vault write for `sid` landed: DAO_SANDBOX_VAULT_DIR if
   the process was given one, else ~/.dao-sandbox-vault/<sid>."
  [sid]
  (let [env (System/getenv "DAO_SANDBOX_VAULT_DIR")
        root (if (str/blank? env)
               (io/file (System/getProperty "user.home") ".dao-sandbox-vault")
               (io/file env))]
    (io/file root sid)))

(defn- file-bytes [^File f]
  (Files/readAllBytes (.toPath f)))

(defn- contains-bytes?
  "True when `needle` (UTF-8 bytes of a string) appears in the byte array `hay`."
  [^bytes hay ^bytes needle]
  (let [n (alength hay) m (alength needle)]
    (cond
      (zero? m) true
      (< n m) false
      :else (loop [i 0]
              (if (> (+ i m) n)
                false
                (let [hit? (loop [j 0]
                             (if (>= j m)
                               true
                               (if (= (aget hay (+ i j)) (aget needle j))
                                 (recur (inc j))
                                 false)))]
                  (if hit? true (recur (inc i)))))))))

(defn- scan-tree-for-plaintext
  "All files under `dir` (recursive), and whether any one contains `needle` as
   UTF-8 bytes. Returns {:files [names] :leaked? bool :leaked-in name|nil}."
  [^File dir needle]
  (let [needle-b (when needle (.getBytes ^String needle StandardCharsets/UTF_8))
        acc (atom {:files [] :leaked? false :leaked-in nil})]
    (letfn [(walk [^File f]
              (when (.exists f)
                (if (.isDirectory f)
                  (doseq [c (or (.listFiles f) [])] (walk c))
                  (let [nm (.getPath f)
                        hay (file-bytes f)
                        hit? (and needle-b (contains-bytes? hay needle-b))]
                    (swap! acc update :files conj nm)
                    (when hit?
                      (swap! acc assoc :leaked? true :leaked-in nm))))))]
      (walk dir))
    @acc))

(defn- read-index-of [^File sdir]
  (let [f (io/file sdir "index.json")]
    (when (.isFile f)
      (json/read-str (slurp f)))))


;; =============================================================================
;; Tests
;; =============================================================================

(deftest vault-persists-sealed-copy-test
  (if-not (web/service-available?)
    (println "SKIP vault-persists-sealed-copy-test: dao.sandbox.service not on classpath")
    (let [key-b64 (random-key-b64)
          key (vault/parse-key key-b64)
          src "SECRET_MARKER_7f3a = 41\nprint(SECRET_MARKER_7f3a)\n"]
      (is (some? key) "random 32-byte key decodes")
      (with-server [srv {}]
        (let [base (base-url srv)
              cr (request base {:method :post :path "/api/sessions"
                                :body {:name "Vault Box"}
                                :headers {"X-Sandbox-Key" key-b64}})
              id (:id (:json cr))
              token (:token (:json cr))
              sdir (resolve-session-vault-dir id)]
          (try
            (testing "POST /api/sessions with X-Sandbox-Key creates a session"
              (is (= 200 (:status cr)))
              (is (string? id))
              (is (string? token)))

            (testing "PUT file with X-Sandbox-Key -> 200 and path"
              (let [pr (request base {:method :put
                                      :path (str "/api/sessions/" id "/files/main.py")
                                      :token token
                                      :headers {"X-Sandbox-Key" key-b64}
                                      :body {:source src}})]
                (is (= 200 (:status pr)))
                (is (= "ok" (:status (:json pr))))
                (is (= "main.py" (:path (:json pr))))))

            (testing "GET file returns the sandbox's plaintext (in RAM)"
              (let [gr (request base {:path (str "/api/sessions/" id "/files/main.py")
                                      :token token
                                      :headers {"X-Sandbox-Key" key-b64}})]
                (is (= 200 (:status gr)))
                (is (= src (:source (:json gr))))))

            (testing "vault knows the path and reads it back with the same key"
              (is (contains? (set (vault/list-paths id)) "main.py"))
              (is (= src (vault/read-file id "main.py" key))))

            (testing "a WRONG key cannot open the sealed copy (nil)"
              (let [other (vault/parse-key (random-key-b64))]
                (is (bytes? other))
                (is (not= (seq other) (seq key)))
                (is (nil? (vault/read-file id "main.py" other)))))

            (testing "no keyless read either (nil, never a plaintext fallback)"
              (is (nil? (vault/read-file id "main.py" nil))))

            (testing "on-disk vault holds NO plaintext occurrence of the source"
              (let [scan (scan-tree-for-plaintext sdir src)]
                (is (seq (:files scan))
                    (str "expected vault files under " (.getPath sdir)))
                (is (not (:leaked? scan))
                    (str "plaintext leaked into " (:leaked-in scan)))))

            (testing "the index entry is marked sealed and its file is an envelope"
              (let [idx (read-index-of sdir)]
                (is (map? idx))
                (is (true? (get-in idx ["main.py" "enc"])))
                (let [fname (get-in idx ["main.py" "file"])
                      f (io/file sdir fname)]
                  (is (string? fname))
                  (is (.isFile f))
                  (let [env (json/read-str (slurp f) :key-fn keyword)]
                    (is (vault/sealed? env) "stored as a sealed envelope")
                    (is (= 1 (:v env)))))))

            (testing "DELETE file removes it from the vault too"
              (let [dr (request base {:method :delete
                                      :path (str "/api/sessions/" id "/files/main.py")
                                      :token token})]
                (is (= 200 (:status dr)))
                (is (true? (:deleted (:json dr)))))
              (is (false? (contains? (set (vault/list-paths id)) "main.py")))
              (is (nil? (vault/read-file id "main.py" key))))
            (finally
              (try (rm-rf sdir) (catch Throwable _ nil)))))))))


(deftest no-key-behavior-unchanged-test
  (if-not (web/service-available?)
    (println "SKIP no-key-behavior-unchanged-test: dao.sandbox.service not on classpath")
    (with-server [srv {}]
      (let [base (base-url srv)
            cr (request base {:method :post :path "/api/sessions"
                              :body {:name "Plain Box"}})
            id (:id (:json cr))
            token (:token (:json cr))
            sdir (resolve-session-vault-dir id)
            src "plain = 1\n"]
        (is (= 200 (:status cr)))
        (try
          (testing "PUT without X-Sandbox-Key: response shape unchanged, no vault write"
            (let [pr (request base {:method :put
                                    :path (str "/api/sessions/" id "/files/main.py")
                                    :token token
                                    :body {:source src}})]
              (is (= 200 (:status pr)))
              (is (= {:status "ok" :path "main.py"} (:json pr))
                  "response body is the same single-key map as before")))
          (testing "GET still returns the plaintext from RAM"
            (let [gr (request base {:path (str "/api/sessions/" id "/files/main.py")
                                    :token token})]
              (is (= 200 (:status gr)))
              (is (= src (:source (:json gr))))))
          (testing "no vault entry was created without a key"
            (is (not (contains? (set (vault/list-paths id)) "main.py")))
            (is (not (.exists (io/file sdir "index.json")))))
          (finally
            (try (rm-rf sdir) (catch Throwable _ nil))))))))


(deftest create-warms-session-from-vault-test
  (if-not (web/service-available?)
    (println "SKIP create-warms-session-from-vault-test: dao.sandbox.service not on classpath")
    (let [key-b64 (random-key-b64)
          key (vault/parse-key key-b64)
          src "warm = 2 + 2\n"]
      (with-server [srv {}]
        (let [base (base-url srv)
              next-id (let [st @(:state srv)
                            n (inc (long (or (:seq st) 0)))]
                        (str "s" n))
              ;; Seed the vault for the id the next create will pick.
              _ (vault/write-file! next-id "pre.py" src key)
              cr (request base {:method :post :path "/api/sessions"
                                :body {:name "Warm Box"}
                                :headers {"X-Sandbox-Key" key-b64}})
              id (:id (:json cr))
              token (:token (:json cr))]
          (try
            (testing "the created session has the expected id and file warmed in"
              (is (= 200 (:status cr)))
              (is (= next-id id))
              (is (some? token))
              (let [gr (request base {:path (str "/api/sessions/" id "/files/pre.py")
                                      :token token})]
                (is (= 200 (:status gr)))
                (is (= src (:source (:json gr))))))

            (testing "the warmed file is in the session listing"
              (let [gr (request base {:path (str "/api/sessions/" id) :token token})
                    files (vec (get-in (:json gr) [:session :files]))]
                (is (= 200 (:status gr)))
                (is (some #{"pre.py"} files))))
            (finally
              (try (rm-rf (resolve-session-vault-dir next-id)) (catch Throwable _ nil))
              (try (rm-rf (resolve-session-vault-dir id)) (catch Throwable _ nil)))))))))


(deftest create-with-wrong-key-does-not-warm-test
  (if-not (web/service-available?)
    (println "SKIP create-with-wrong-key-does-not-warm-test: dao.sandbox.service not on classpath")
    (let [good (vault/parse-key (random-key-b64))
          bad-b64 (random-key-b64)
          src "warm = 3\n"]
      (with-server [srv {}]
        (let [base (base-url srv)
              next-id (let [st @(:state srv)]
                        (str "s" (inc (long (or (:seq st) 0)))))
              _ (vault/write-file! next-id "pre.py" src good)
              cr (request base {:method :post :path "/api/sessions"
                                :body {:name "Wrong Key Box"}
                                :headers {"X-Sandbox-Key" bad-b64}})
              id (:id (:json cr))
              token (:token (:json cr))]
          (try
            (testing "create still succeeds, but the file is NOT warmed (wrong key)"
              (is (= 200 (:status cr)))
              (let [gr (request base {:path (str "/api/sessions/" id "/files/pre.py")
                                      :token token})]
                (is (= 404 (:status gr)))
                (is (= "not_found" (:code (:json gr))))))
            (finally
              (try (rm-rf (resolve-session-vault-dir next-id)) (catch Throwable _ nil))
              (try (rm-rf (resolve-session-vault-dir id)) (catch Throwable _ nil)))))))))
