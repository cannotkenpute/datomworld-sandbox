(ns dao.sandbox.vault-test
  "Vault: AES-GCM at-rest sealing with a browser-held key.

  Every test passes an explicit temp `dir` as the trailing argument so nothing
  touches ~/.dao-sandbox-vault; `vault-root` resolution is tested separately."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dao.sandbox.vault :as vault])
  (:import (java.io File)
           (java.nio.file Files)
           (java.security MessageDigest)
           (java.util Base64)))

;; ---------------------------------------------------------------------------
;; helpers

(defn- fresh-dir []
  (str (Files/createTempDirectory "sbx-vault-test" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- rm-rf [dir]
  (letfn [(walk [^File f]
            (when (.isDirectory f)
              (doseq [c (.listFiles f)] (walk c)))
            (.delete f))]
    (walk (io/file dir))))

(defmacro with-vault
  "Binds `dir` to a fresh temp vault root, cleans it up after `body`."
  [[dir] & body]
  `(let [~dir (fresh-dir)]
     (try ~@body
          (finally (rm-rf ~dir)))))

(def ^:private b64-decoder (Base64/getDecoder))

(defn- b64-encode ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn- b64-decode ^bytes [^String s]
  (.decode (Base64/getDecoder) (str s)))

(defn- b64 ^String [^bytes bs] (b64-encode bs))

(defn- unb64 [^String s] (b64-decode s))

(defn- sha256-hex [s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" (bit-and % 0xff))
                    (.digest md (.getBytes (str s) "UTF-8"))))))

(defn- enc-file [sid path dir]
  (io/file (vault/session-dir sid dir) (str (sha256-hex path) ".enc")))

(defn- index-of [sid dir]
  (json/read-str (slurp (io/file (vault/session-dir sid dir) "index.json"))))

(def ^:private key-b64*
  "32 bytes (0..31), standard base64, 44 chars with one '=' pad."
  (b64 (byte-array 32 (map byte (range 32)))))

(def ^:private test-key (vault/parse-key key-b64*))

(def ^:private wrong-key2 (vault/parse-key (b64 (byte-array 32 (byte 7)))))

;; ---------------------------------------------------------------------------
;; key parsing

(deftest parse-key-test
  (testing "a valid standard-base64 32-byte test-key decodes to a 32-byte array"
    (let [k (vault/parse-key key-b64*)]
      (is (bytes? k))
      (is (= 32 (alength ^bytes k)))
      (is (= key-b64* (b64 k)))))
  (testing "whitespace around/between base64 chars is ignored"
    (let [spaced (str "  " (subs key-b64* 0 10) "\n" (subs key-b64* 10 20)
                      " \t" (subs key-b64* 20) "  ")]
      (is (= (seq test-key) (seq (vault/parse-key spaced))))))
  (testing "url-safe alphabet accepted; padding optional"
    (let [raw (byte-array (repeat 32 (unchecked-byte 0xfb)))
          std (b64 raw)
          url (str/replace (str/replace std "+" "-") "/" "_")
          unpadded (str/replace key-b64* "=" "")]
      (is (bytes? (vault/parse-key url)))
      (is (= (seq raw) (seq (vault/parse-key url))))
      (is (= (seq raw) (seq (vault/parse-key std))))
      (is (bytes? (vault/parse-key unpadded)))
      (is (= key-b64* (b64 (vault/parse-key unpadded))))))
  (testing "invalid keys are nil and never throw"
    (is (nil? (vault/parse-key nil)))
    (is (nil? (vault/parse-key "")))
    (is (nil? (vault/parse-key "   ")))
    (is (nil? (vault/parse-key "not base64 !!!")))
    (is (nil? (vault/parse-key (b64 (byte-array 3)))))
    (is (nil? (vault/parse-key (b64 (byte-array 31)))))
    (is (nil? (vault/parse-key (b64 (byte-array 33)))))
    (is (nil? (vault/parse-key 12345)))
    (is (nil? (vault/parse-key {:x 1})))))

;; ---------------------------------------------------------------------------
;; envelope

(deftest encrypt-decrypt-roundtrip-test
  (testing "round-trip encrypt/decrypt with the right key"
    (doseq [plain ["" "print('hello')" "line1\nline2\ttab" "unicode: λ → 日本語 🚀"
                   (apply str (repeat 1000 "abcdefghij"))]]
      (let [env (vault/encrypt test-key plain)]
        (is (= 1 (:v env)))
        (is (= "A256GCM" (:alg env)))
        (is (= plain (vault/decrypt test-key env))))))
  (testing "iv is 12 bytes; ciphertext carries a 16-byte GCM tag"
    (let [env (vault/encrypt test-key "x")
          iv (unb64 (:iv env))
          ct (unb64 (:ct env))]
      (is (= 12 (alength iv)))
      (is (= (+ 1 16) (alength ct)))))
  (testing "wrong key returns nil"
    (let [env (vault/encrypt test-key "secret")]
      (is (nil? (vault/decrypt wrong-key2 env)))
      (is (= "secret" (vault/decrypt test-key env)))))
  (testing "tampered ciphertext / iv / bad envelope return nil, never throw"
    (let [env (vault/encrypt test-key "secret")
          flip (fn [s] (str (if (= \A (first s)) "B" "A") (subs s 1)))]
      (is (nil? (vault/decrypt test-key (update env :ct flip))))
      (is (nil? (vault/decrypt test-key (update env :iv flip))))
      (is (nil? (vault/decrypt test-key (assoc env :ct "short"))))
      (is (nil? (vault/decrypt test-key nil)))
      (is (nil? (vault/decrypt test-key "not a map")))
      (is (nil? (vault/decrypt test-key (assoc env :v 2))))
      (is (nil? (vault/decrypt test-key (assoc env :alg "A128CBC"))))
      (is (nil? (vault/decrypt test-key (assoc env :iv "!!!"))))
      (is (nil? (vault/decrypt nil env)))
      (is (nil? (vault/decrypt (byte-array 16) env))))))

(deftest fresh-iv-test
  (testing "a fresh random IV means two encryptions of the same plaintext differ"
    (let [a (vault/encrypt test-key "same plaintext")
          b (vault/encrypt test-key "same plaintext")]
      (is (not= (:iv a) (:iv b)))
      (is (not= (:ct a) (:ct b)))
      (is (not= a b))
      (is (= "same plaintext" (vault/decrypt test-key a)))
      (is (= "same plaintext" (vault/decrypt test-key b)))))
  (testing "50 seals of the same input produce 50 distinct IVs"
    (let [ivs (repeatedly 50 #(:iv (vault/encrypt test-key "x")))]
      (is (= 50 (count (distinct ivs)))))))

(deftest sealed-predicate-test
  (testing "sealed? true for our envelopes"
    (is (true? (vault/sealed? (vault/encrypt test-key "hi"))))
    (is (true? (vault/sealed? {:v 1 :alg "A256GCM" :iv "aaaa" :ct "bbbb"}))))
  (testing "sealed? false for everything else"
    (is (false? (vault/sealed? nil)))
    (is (false? (vault/sealed? "string")))
    (is (false? (vault/sealed? {:path "a.py" :plain "x"})))
    (is (false? (vault/sealed? {:v 2 :alg "A256GCM" :iv "a" :ct "b"})))
    (is (false? (vault/sealed? {:v 1 :alg "A128GCM" :iv "a" :ct "b"})))
    (is (false? (vault/sealed? {:v 1 :alg "A256GCM" :iv "a"})))
    (is (false? (vault/sealed? {:v 1 :alg "A256GCM" :ct "b"})))
    (is (false? (vault/sealed? {:v 1 :alg "A256GCM" :iv 1 :ct 2})))))

;; ---------------------------------------------------------------------------
;; sealed files on disk

(deftest write-read-roundtrip-test
  (with-vault [dir]
    (testing "write-file! + read-file round trip with the right key"
      (let [res (vault/write-file! "s1" "app.py" "(print 1)" test-key dir)]
        (is (= {:path "app.py" :sealed true} res))
        (is (= "(print 1)" (vault/read-file "s1" "app.py" test-key dir)))))
    (testing "stored at <sha256(path)>.enc as a JSON envelope, not the source"
      (let [f (enc-file "s1" "app.py" dir)
            raw (slurp f)
            env (json/read-str raw)]
        (is (.isFile f))
        (is (not (str/includes? raw "(print 1)")))
        (is (true? (vault/sealed? env)))
        (is (= "(print 1)" (vault/decrypt test-key env)))))
    (testing "index.json records the entry and holds neither plaintext nor the key"
      (let [idx (index-of "s1" dir)
            row (get idx "app.py")
            raw (slurp (io/file (vault/session-dir "s1" dir) "index.json"))]
        (is (map? row))
        (is (true? (get row "enc")))
        (is (= (str (sha256-hex "app.py") ".enc") (get row "file")))
        (is (not (str/includes? raw "(print 1)")))
        (is (not (str/includes? raw key-b64*)))))
    (testing "read without the test-key returns nil for a sealed file (no fallback)"
      (is (nil? (vault/read-file "s1" "app.py" nil dir))))
    (testing "read with the wrong test-key returns nil"
      (is (nil? (vault/read-file "s1" "app.py" wrong-key2 dir))))
    (testing "a tampered .enc file returns nil"
      (let [f (enc-file "s1" "app.py" dir)
            env (json/read-str (slurp f))
            raw-ct (get env "ct")
            tampered (str (if (= \A (first raw-ct)) "B" "A") (subs raw-ct 1))]
        (is (not= raw-ct tampered))
        (spit f (json/write-str (assoc env "ct" tampered)))
        (is (nil? (vault/read-file "s1" "app.py" test-key dir)))
        (spit f (json/write-str env))
        (is (= "(print 1)" (vault/read-file "s1" "app.py" test-key dir)))))
    (testing "overwrite replaces content and keeps one index row"
      (vault/write-file! "s1" "app.py" "v2" test-key dir)
      (is (= "v2" (vault/read-file "s1" "app.py" test-key dir)))
      (is (= ["app.py"] (vault/list-paths "s1" dir))))
    (testing "multiple paths in one session"
      (vault/write-file! "s1" "src/main.py" "main" test-key dir)
      (vault/write-file! "s1" "lib/util.py" "util" test-key dir)
      (is (= "main" (vault/read-file "s1" "src/main.py" test-key dir)))
      (is (= "util" (vault/read-file "s1" "lib/util.py" test-key dir)))
      (is (= ["app.py" "lib/util.py" "src/main.py"]
             (vault/list-paths "s1" dir))))))

;; ---------------------------------------------------------------------------
;; plaintext compatibility

(deftest plaintext-fallback-test
  (with-vault [dir]
    (testing "nil test-key writes plaintext JSON and reads back without a test-key"
      (let [res (vault/write-file! "s2" "notes.txt" "plain text" nil dir)]
        (is (= {:path "notes.txt" :sealed false} res))
        (is (= "plain text" (vault/read-file "s2" "notes.txt" nil dir)))))
    (testing "the plain file is JSON {:path .. :plain ..} under the hashed name"
      (let [f (enc-file "s2" "notes.txt" dir)
            m (json/read-str (slurp f))]
        (is (.isFile f))
        (is (= "notes.txt" (get m "path")))
        (is (= "plain text" (get m "plain")))
        (is (not (vault/sealed? m)))))
    (testing "a plain entry is readable with a test-key too (nothing to decrypt)"
      (is (= "plain text" (vault/read-file "s2" "notes.txt" test-key dir))))
    (testing "index marks the entry as not encrypted"
      (is (false? (get-in (index-of "s2" dir) ["notes.txt" "enc"]))))
    (testing "sealed and plain files coexist in a session"
      (vault/write-file! "s2" "secret.py" "sealed body" test-key dir)
      (is (= "sealed body" (vault/read-file "s2" "secret.py" test-key dir)))
      (is (nil? (vault/read-file "s2" "secret.py" nil dir)))
      (is (= "plain text" (vault/read-file "s2" "notes.txt" nil dir)))
      (is (= ["notes.txt" "secret.py"] (vault/list-paths "s2" dir))))))

;; ---------------------------------------------------------------------------
;; listing / deleting

(deftest list-paths-persistence-test
  (with-vault [dir]
    (vault/write-file! "s3" "a.py" "a" test-key dir)
    (vault/write-file! "s3" "b/c.py" "c" test-key dir)
    (vault/write-file! "s3" "d.txt" "d" nil dir)
    (testing "list-paths returns the stored paths, sorted, from index.json"
      (is (= ["a.py" "b/c.py" "d.txt"] (vault/list-paths "s3" dir))))
    (testing "index.json on disk holds the same keys (survives a restart)"
      (is (= #{"a.py" "b/c.py" "d.txt"} (set (keys (index-of "s3" dir)))))
      (is (= ["a.py" "b/c.py" "d.txt"] (vault/list-paths "s3" dir))))
    (testing "sessions are isolated"
      (vault/write-file! "s4" "other.py" "o" test-key dir)
      (is (= ["a.py" "b/c.py" "d.txt"] (vault/list-paths "s3" dir)))
      (is (= ["other.py"] (vault/list-paths "s4" dir))))
    (testing "unknown session lists []"
      (is (= [] (vault/list-paths "nope" dir))))))

(deftest delete-file-test
  (with-vault [dir]
    (vault/write-file! "s5" "one.py" "1" test-key dir)
    (vault/write-file! "s5" "two.py" "2" test-key dir)
    (let [sdir (vault/session-dir "s5" dir)
          encs #(set (map (fn [f] (.getName ^File f))
                          (filter (fn [f] (str/ends-with? (.getName ^File f) ".enc"))
                                  (.listFiles (io/file sdir)))))]
      (testing "delete removes the path from disk + index"
        (is (true? (vault/delete-file! "s5" "one.py" dir)))
        (is (= ["two.py"] (vault/list-paths "s5" dir)))
        (is (nil? (vault/read-file "s5" "one.py" test-key dir)))
        (is (not (.exists (enc-file "s5" "one.py" dir))))
        (is (= #{(str (sha256-hex "two.py") ".enc")} (encs))))
      (testing "deleting a missing path is false and harmless"
        (is (false? (vault/delete-file! "s5" "one.py" dir)))
        (is (false? (vault/delete-file! "s5" "ghost.py" dir)))
        (is (= ["two.py"] (vault/list-paths "s5" dir))))
      (testing "the rest stays readable"
        (is (= "2" (vault/read-file "s5" "two.py" test-key dir))))))
  (with-vault [dir]
    (testing "delete works for plaintext entries too"
      (vault/write-file! "s6" "p.txt" "p" nil dir)
      (is (true? (vault/delete-file! "s6" "p.txt" dir)))
      (is (= [] (vault/list-paths "s6" dir)))
      (is (nil? (vault/read-file "s6" "p.txt" nil dir)))
      (is (not (.exists (enc-file "s6" "p.txt" dir)))))))

;; ---------------------------------------------------------------------------
;; path safety

(deftest path-safety-test
  (with-vault [dir]
    (testing "unsafe paths are rejected by write/read/delete"
      (doseq [bad ["../evil.py" "a/../b.py" "/abs.py" "a\\b.py" "a\u0000b.py"
                   "a\nb.py" "" "   " "." "a/./b.py"]]
        (is (thrown? IllegalArgumentException (vault/write-file! "s7" bad "x" test-key dir))
            (str "write should reject " (pr-str bad)))
        (is (thrown? IllegalArgumentException (vault/read-file "s7" bad test-key dir))
            (str "read should reject " (pr-str bad)))
        (is (thrown? IllegalArgumentException (vault/delete-file! "s7" bad dir))
            (str "delete should reject " (pr-str bad)))))
    (testing "safe paths are accepted"
      (doseq [good ["a.py" "dir/a.py" "a/b/c.txt" "with space.py" ".hidden"]]
        (is (true? (:sealed (vault/write-file! "s7" good "x" test-key dir))))
        (is (= "x" (vault/read-file "s7" good test-key dir)))))
    (testing "nothing was written outside the session directory"
      (let [root (io/file dir)]
        (is (= ["s7"] (mapv #(.getName ^File %) (.listFiles root))))
        (is (= 1 (count (.listFiles root))))))
    (testing "a traversal-shaped session id is rejected"
      (is (thrown? IllegalArgumentException (vault/session-dir "../escape" dir)))
      (is (thrown? IllegalArgumentException (vault/session-dir "" dir)))
      (is (thrown? IllegalArgumentException (vault/session-dir nil dir))))))

;; ---------------------------------------------------------------------------
;; root resolution / misc

(deftest vault-root-resolution-test
  (testing "vault-root is a File; default is ~/.dao-sandbox-vault"
    (is (instance? File (vault/vault-root)))
    (when-not (System/getenv "DAO_SANDBOX_VAULT_DIR")
      (is (= (io/file (System/getProperty "user.home") ".dao-sandbox-vault")
             (vault/vault-root)))
      (is (= (io/file (System/getProperty "user.home") ".dao-sandbox-vault" "sess-1")
             (vault/session-dir "sess-1")))))
  (testing "session-dir under an explicit root"
    (is (= (io/file "/tmp/x" "sess-1") (vault/session-dir "sess-1" (io/file "/tmp/x"))))))

(deftest many-writes-test
  (with-vault [dir]
    (testing "many writes in one session keep the index consistent"
      (doseq [i (range 30)]
        (vault/write-file! "s8" (str "f" i ".py") (str "content-" i) test-key dir))
      (is (= 30 (count (vault/list-paths "s8" dir))))
      (is (= "content-17" (vault/read-file "s8" "f17.py" test-key dir)))
      (is (= 30 (count (filter #(str/ends-with? % ".enc")
                               (map #(.getName ^File %)
                                    (.listFiles (io/file (vault/session-dir "s8" dir)))))))))))
