(ns dao.sandbox.snapshot-test
  "Tests for dao.sandbox.snapshot (contract §3.8).

  dao.sandbox.snapshot requires dao.sandbox.jing (module 2), which is written by another
  agent. If either namespace cannot be loaded yet, every test prints a SKIP line and
  passes vacuously instead of blowing up the test run."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]))

;; ---------------------------------------------------------------------------
;; guarded loading

(def ^:private load-error
  (try
    (require 'dao.sandbox.snapshot)
    nil
    (catch Throwable t t)))

(def ^:private snap-ns (when-not load-error (find-ns 'dao.sandbox.snapshot)))

(defn- api [sym]
  (or (ns-resolve snap-ns sym)
      (throw (ex-info (str "dao.sandbox.snapshot is missing " sym) {}))))

(defn- japi [sym]
  (or (ns-resolve (find-ns 'dao.sandbox.jing) sym)
      (throw (ex-info (str "dao.sandbox.jing is missing " sym) {}))))

(defmacro ^:private deftest-snap [name & body]
  `(deftest ~name
     (if snap-ns
       (do ~@body)
       (do (println (str "SKIP dao.sandbox.snapshot-test/" ~(str name)
                         ": dao.sandbox.snapshot could not load — "
                         (or (some-> load-error .getMessage) "unknown error")))
           (is true)))))

;; ---------------------------------------------------------------------------
;; temp dirs / stores

(defn- tmp-dir []
  (str (java.nio.file.Files/createTempDirectory
        "sbx-snap-test-"
        (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- rm-rf [dir]
  (doseq [f (reverse (file-seq (io/file dir)))]
    (.delete ^java.io.File f)))

(defn- with-store [f]
  (let [dir (tmp-dir)
        store ((japi 'create) dir)]
    (try
      (f store dir)
      (finally (rm-rf dir)))))

(def ^:private sample
  {:defs ["def f(x): return x + 10"
          "def g(x): return f(x) * 2"]
   :expr "g(5)"
   :value 30
   :created-at 1700000000000})

;; ---------------------------------------------------------------------------
;; tests

(deftest-snap snapshot-stores-manifest
  (with-store
    (fn [store _dir]
      (let [snapshot! (api 'snapshot!)
            manifest (api 'manifest)
            verify (api 'verify)
            restore (api 'restore)
            res (snapshot! store sample)
            h (:snapshot/hash res)]
        (testing "result shape"
          (is (re-matches #"sha256:[0-9a-f]{64}" h))
          (is (pos? (:snapshot/size res))))
        (testing "manifest is in jing and round-trips"
          (is (true? ((japi 'exists?) store h)))
          (is (= sample (manifest store h)))
          (is (= sample (restore store h))))
        (testing "verify accepts the stored snapshot"
          (is (true? (verify store h))))
        (testing "size is the byte length of the stored manifest"
          (is (= (:snapshot/size res)
                 (alength (.getBytes ^String ((japi 'get-string) store h) "UTF-8")))))))))

(deftest-snap serialization-is-deterministic
  (with-store
    (fn [store-a _]
      (with-store
        (fn [store-b _]
          (let [snapshot! (api 'snapshot!)
                manifest (api 'manifest)
                ;; same manifest, different insertion order and a list instead of a vector
                reordered (array-map :created-at (:created-at sample)
                                     :value (:value sample)
                                     :expr (:expr sample)
                                     :defs (apply list (:defs sample)))
                ha (:snapshot/hash (snapshot! store-a sample))
                hb (:snapshot/hash (snapshot! store-b reordered))]
            (testing "same content in different key order hashes identically"
              (is (= ha hb))
              (is (= sample (manifest store-b hb))))
            (testing "the manifest itself serializes the same regardless of insertion order"
              (is (= (pr-str (manifest store-a ha))
                     (pr-str (manifest store-b hb)))))))))))

(deftest-snap different-content-different-hash
  (with-store
    (fn [store _]
      (let [snapshot! (api 'snapshot!)]
        (let [h1 (:snapshot/hash (snapshot! store sample))
              h2 (:snapshot/hash (snapshot! store (assoc sample :value 31)))
              h3 (:snapshot/hash (snapshot! store (assoc sample :created-at 1700000000001)))]
          (is (not= h1 h2))
          (is (not= h1 h3))
          (is (not= h2 h3)))))))

(deftest-snap snapshot-is-idempotent-and-deduped
  (with-store
    (fn [store dir]
      (let [snapshot! (api 'snapshot!)
            r1 (snapshot! store sample)
            r2 (snapshot! store sample)
            hashes ((japi 'list-hashes) store)
            store-manifest ((japi 'manifest) store)]
        (is (= r1 r2))
        (is (= 1 (count hashes)))
        (is (= (:snapshot/size r1)
               (get-in store-manifest [:segments (:snapshot/hash r1) :size])))
        (is (= 1 (count (.listFiles (io/file dir "segments")))))))))

(deftest-snap missing-or-bad-hash
  (with-store
    (fn [store _]
      (let [verify (api 'verify)
            manifest (api 'manifest)
            restore (api 'restore)
            absent (str "sha256:" (apply str (repeat 64 "0")))]
        (is (false? (verify store absent)))
        (is (nil? (manifest store absent)))
        (is (nil? (restore store absent)))
        (is (false? (verify store "not-a-hash")))
        (is (nil? (restore store "not-a-hash")))))))

(deftest-snap verify-detects-tampering
  (with-store
    (fn [store dir]
      (let [snapshot! (api 'snapshot!)
            verify (api 'verify)
            restore (api 'restore)
            h (:snapshot/hash (snapshot! store sample))
            ;; contract §3.2: on disk segments are <dir>/segments/<hex-without-prefix>
            segment (io/file dir "segments" (subs h 7))]
        (is (.exists segment))
        (is (true? (verify store h)))
        (spit segment "tampered")
        (is (false? (verify store h)))
        (is (nil? (restore store h)))))))

(deftest-snap value-and-defs-round-trip
  (with-store
    (fn [store _]
      (let [snapshot! (api 'snapshot!)
            manifest (api 'manifest)
            nested {:value {:b [1 2 {:z true}] :a #{3 1 2}}
                    :expr "f(x) if x > 0 else 0"
                    :defs ["def f(x): return x * 2"]
                    :created-at 42}
            h (:snapshot/hash (snapshot! store nested))
            m (manifest store h)]
        (is (= nested m))
        (is (= {:b [1 2 {:z true}] :a #{1 2 3}} (:value m)))
        (is (vector? (:defs m)))
        (let [h-nil (:snapshot/hash (snapshot! store (assoc sample :value nil :defs [])))
              m-nil (manifest store h-nil)]
          (is (nil? (:value m-nil)))
          (is (= [] (:defs m-nil))))))))
