(ns dao.sandbox.jing-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dao.sandbox.jing :as jing])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files Path Paths)
           (java.nio.file.attribute FileAttribute)
           (java.util Arrays Comparator)))

(def ^:dynamic *dir* nil)
(def ^:dynamic *store* nil)

(defn- delete-tree [^Path p]
  (when (Files/exists p (make-array java.nio.file.LinkOption 0))
    (if (Files/isDirectory p (make-array java.nio.file.LinkOption 0))
      (do
        (with-open [s (Files/list p)]
          (doseq [^Path c (.toList s)]
            (delete-tree c)))
        (Files/delete p))
      (Files/delete p))))

(use-fixtures :each
  (fn [f]
    (let [dir (Files/createTempDirectory "dao-jing-test-" (make-array FileAttribute 0))]
      (try
        (binding [*dir* (str dir)
                  *store* (jing/create (str dir))]
          (f))
        (finally
          (delete-tree dir))))))

(deftest create-makes-dirs
  (let [nested (str *dir* "/a/b/c")
        store (jing/create nested)
        seg (Paths/get (:dir store) (into-array String ["segments"]))]
    (is (= (str (.normalize (.toAbsolutePath (Paths/get nested (make-array String 0)))))
           (:dir store)))
    (is (Files/isDirectory seg (make-array java.nio.file.LinkOption 0)))
    (is (= #{:dir} (set (keys store))))))

(deftest put-string-roundtrip
  (let [{:keys [hash size]} (jing/put! *store* "hello, 世界\n")
        hex (subs hash 7)]
    (testing "hash format and shape"
      (is (re-matches #"sha256:[0-9a-f]{64}" hash))
      (is (= 14 size))
      (is (= (alength (.getBytes "hello, 世界\n" StandardCharsets/UTF_8)) size)))
    (testing "stored at <dir>/segments/<hex>"
      (is (Files/isRegularFile
           (Paths/get (:dir *store*) (into-array String ["segments" hex]))
           (make-array java.nio.file.LinkOption 0))))
    (testing "roundtrip"
      (is (jing/exists? *store* hash))
      (is (= "hello, 世界\n" (jing/get-string *store* hash)))
      (is (Arrays/equals (.getBytes "hello, 世界\n" StandardCharsets/UTF_8)
                         (jing/get-bytes *store* hash))))))

(deftest known-sha256-vector
  (is (= "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
         (:hash (jing/put! *store* "abc"))))
  (is (= 3 (:size (jing/put! *store* "abc")))))

(deftest put-bytes-and-empty
  (let [all (byte-array (map unchecked-byte (range 256)))
        {:keys [hash size]} (jing/put! *store* all)]
    (is (= 256 size))
    (is (re-matches #"sha256:[0-9a-f]{64}" hash))
    (is (Arrays/equals all (jing/get-bytes *store* hash))))
  (let [{:keys [hash size]} (jing/put! *store* (byte-array 0))]
    (is (= 0 size))
    (is (= 0 (alength (jing/get-bytes *store* hash))))
    (is (= "" (jing/get-string *store* hash)))))

(deftest string-and-bytes-give-same-hash
  (is (= (:hash (jing/put! *store* "same"))
         (:hash (jing/put! *store* (.getBytes "same" StandardCharsets/UTF_8))))))

(deftest put-is-idempotent-written-once
  (let [a (jing/put! *store* "idempotent payload")
        seg (Paths/get (:dir *store*) (into-array String ["segments" (subs (:hash a) 7)]))
        ino-before (Files/getAttribute seg "unix:ino" (make-array java.nio.file.LinkOption 0))
        mtime-before (Files/getLastModifiedTime seg (make-array java.nio.file.LinkOption 0))]
    (Thread/sleep 20)
    (let [b (jing/put! *store* "idempotent payload")
          c (jing/put! *store* (byte-array (.getBytes "idempotent payload" StandardCharsets/UTF_8)))]
      (is (= a b c))
      (is (= [a a] (mapv #(select-keys % [:hash :size]) [b c])))
      (is (= 1 (count (jing/list-hashes *store*))))
      (is (= ino-before (Files/getAttribute seg "unix:ino" (make-array java.nio.file.LinkOption 0))))
      (is (= mtime-before (Files/getLastModifiedTime seg (make-array java.nio.file.LinkOption 0))))
      (is (= "idempotent payload" (jing/get-string *store* (:hash a)))))))

(deftest dedupe-across-distinct-inputs
  (let [h1 (:hash (jing/put! *store* "dup"))
        h2 (:hash (jing/put! *store* "dup"))
        h3 (:hash (jing/put! *store* "other"))]
    (is (= h1 h2))
    (is (not= h1 h3))
    (is (= 2 (count (jing/list-hashes *store*))))
    (is (= (sort [h1 h3]) (jing/list-hashes *store*)) "list-hashes is sorted")))

(deftest missing-lookups
  (let [missing "sha256:0000000000000000000000000000000000000000000000000000000000000000"]
    (is (false? (jing/exists? *store* missing)))
    (is (nil? (jing/get-bytes *store* missing)))
    (is (nil? (jing/get-string *store* missing)))
    (is (nil? (jing/get-bytes *store* "not-a-hash")))
    (is (nil? (jing/get-string *store* "sha256:short")))
    (is (false? (jing/exists? *store* "not-a-hash")))))

(deftest empty-store-shape
  (is (= [] (jing/list-hashes *store*)))
  (is (= {:version 1 :segments {}} (jing/manifest *store*))))

(deftest manifest-shape
  (let [m1 (jing/put! *store* "alpha")
        m2 (jing/put! *store* "beta beta beta")
        m3 (jing/put! *store* "alpha")
        man (jing/manifest *store*)]
    (is (= 1 (:version man)))
    (is (= #{(:hash m1) (:hash m2)} (set (keys (:segments man)))))
    (is (= 2 (count (:segments man))))
    (is (= {:size 5} (get (:segments man) (:hash m1))))
    (is (= {:size 14} (get (:segments man) (:hash m2))))
    (is (= (:hash m1) (:hash m3)))
    (is (= (sorted-map (:hash m1) {:size 5} (:hash m2) {:size 14})
           (:segments man)))
    (is (= (jing/list-hashes *store*) (vec (keys (:segments man)))))))

(deftest prefix-tolerance-on-reads
  (let [h (:hash (jing/put! *store* "tolerant"))
        hex (subs h 7)]
    (is (= "tolerant" (jing/get-string *store* hex)))
    (is (true? (jing/exists? *store* hex)))
    (is (Arrays/equals (.getBytes "tolerant" StandardCharsets/UTF_8)
                       (jing/get-bytes *store* hex)))))
