(ns dao.sandbox.shibi-test
  (:require [clojure.test :refer [deftest is testing]]
            [dao.sandbox.shibi :as shibi]))

(def secret "correct horse battery staple")
(def now 1700000000000)

(defn- sample-token
  ([] (sample-token {}))
  ([overrides]
   (shibi/mint (merge {:issuer "dao" :grantee "alice"
                       :caps #{:sandbox/read :sandbox/eval}
                       :secret secret
                       :expires-at (+ now 60000)}
                      overrides))))

(deftest mint-shape
  (testing "mint produces the contract token map, signed"
    (let [t (sample-token)]
      (is (string? (:token/id t)))
      (is (seq (:token/id t)))
      (is (= "dao" (:token/issuer t)))
      (is (= "alice" (:token/grantee t)))
      (is (= #{:sandbox/read :sandbox/eval} (:token/caps t)))
      (is (= (+ now 60000) (:token/expires-at t)))
      (is (string? (:token/sig t)))
      (is (= 64 (count (:token/sig t))))
      (is (re-matches #"[0-9a-f]{64}" (:token/sig t)))))
  (testing "mint normalises caps to a set and allows a nil expiry"
    (let [t (sample-token {:caps [:sandbox/read] :expires-at nil})]
      (is (= #{:sandbox/read} (:token/caps t)))
      (is (contains? t :token/expires-at))
      (is (nil? (:token/expires-at t)))))
  (testing "every mint gets a distinct id"
    (is (not= (:token/id (sample-token)) (:token/id (sample-token))))))

(deftest verify-checks-signature
  (let [t (sample-token)]
    (is (true? (shibi/verify t secret)))
    (testing "wrong secret"
      (is (false? (shibi/verify t "wrong secret"))))
    (testing "missing mangle"
      (is (false? (shibi/verify (dissoc t :token/sig) secret)))
      (is (false? (shibi/verify nil secret)))
      (is (false? (shibi/verify "not-a-token" secret))))
    (testing "tampering with any field breaks the signature"
      (is (false? (shibi/verify (update t :token/caps conj :sandbox/write) secret)))
      (is (false? (shibi/verify (assoc t :token/caps #{:sandbox/read}) secret)))
      (is (false? (shibi/verify (assoc t :token/grantee "mallory") secret)))
      (is (false? (shibi/verify (assoc t :token/issuer "mallory") secret)))
      (is (false? (shibi/verify (assoc t :token/id "tok-other") secret)))
      (is (false? (shibi/verify (assoc t :token/expires-at (+ now 999999)) secret)))
      (is (false? (shibi/verify (assoc t :token/sig (apply str (repeat 64 "0"))) secret)))))
  (testing "sign is deterministic and idempotent"
    (let [t (sample-token)]
      (is (= (:token/sig t) (:token/sig (shibi/sign t secret))))
      (is (= t (shibi/sign (dissoc t :token/sig) secret))))))

(deftest allows-capability-and-expiry
  (let [t (sample-token)]
    (testing "cap present"
      (is (true? (shibi/allows? t :sandbox/read now)))
      (is (true? (shibi/allows? t :sandbox/eval now))))
    (testing "cap absent"
      (is (false? (shibi/allows? t :sandbox/write now)))
      (is (false? (shibi/allows? t :sandbox/snapshot now)))
      (is (false? (shibi/allows? t :sandbox/lease now))))
    (testing "expiry"
      (is (true? (shibi/allows? t :sandbox/read (dec (+ now 60000)))))
      (is (false? (shibi/allows? t :sandbox/read (+ now 60000))))
      (is (false? (shibi/allows? t :sandbox/read (+ now 6000000)))))
    (testing "no expiry means never expires"
      (let [t (sample-token {:expires-at nil})]
        (is (true? (shibi/allows? t :sandbox/read (+ now 100000000000))))))
    (testing "a token without a signature is not allowed"
      (is (false? (shibi/allows? (dissoc t :token/sig) :sandbox/read now))))
    (testing "4-arity also verifies the signature"
      (is (true? (shibi/allows? t :sandbox/read now secret)))
      (is (false? (shibi/allows? t :sandbox/read now "wrong secret")))
      (is (false? (shibi/allows? (assoc t :token/caps #{:sandbox/write})
                                 :sandbox/write now secret))))))

(deftest attenuate-narrows-and-resigns
  (let [t       (sample-token)
        narrow  (shibi/attenuate t #{:sandbox/read} secret)]
    (testing "caps are narrowed and the result is re-signed"
      (is (= #{:sandbox/read} (:token/caps narrow)))
      (is (true? (shibi/verify narrow secret)))
      (is (not= (:token/sig t) (:token/sig narrow)))
      (is (= (:token/id t) (:token/id narrow)))
      (is (= (:token/expires-at t) (:token/expires-at narrow))))
    (testing "the attenuated token allows only what it kept"
      (is (true? (shibi/allows? narrow :sandbox/read now)))
      (is (false? (shibi/allows? narrow :sandbox/eval now))))
    (testing "attenuating cannot widen"
      (let [wide (shibi/attenuate t #{:sandbox/read :sandbox/write} secret)]
        (is (= #{:sandbox/read} (:token/caps wide)))
        (is (false? (shibi/allows? wide :sandbox/write now)))
        (is (true? (shibi/verify wide secret)))))
    (testing "the original token is untouched"
      (is (= #{:sandbox/read :sandbox/eval} (:token/caps t)))
      (is (true? (shibi/verify t secret))))
    (testing "chained attenuation keeps narrowing only"
      (let [n2 (shibi/attenuate narrow #{:sandbox/read :sandbox/eval} secret)]
        (is (= #{:sandbox/read} (:token/caps n2)))
        (is (true? (shibi/verify n2 secret)))))
    (testing "an attenuated token signed with another secret does not verify"
      (is (false? (shibi/verify (shibi/attenuate t #{:sandbox/read} "other") secret))))))

(deftest bearer-roundtrip
  (let [t (sample-token)]
    (testing "bearer is a Base64 string"
      (is (string? (shibi/bearer t)))
      (is (not (re-find #"\s" (shibi/bearer t)))))
    (testing "from-bearer recovers the exact token"
      (is (= t (shibi/from-bearer (shibi/bearer t))))
      (is (true? (shibi/verify (shibi/from-bearer (shibi/bearer t)) secret)))
      (is (= "dao" (:token/issuer (shibi/from-bearer (shibi/bearer t))))))
    (testing "bearer of a nil-expiry token round-trips with expires-at nil"
      (let [t2 (sample-token {:expires-at nil})]
        (is (= t2 (shibi/from-bearer (shibi/bearer t2))))))
    (testing "garbage decodes to nil, never throws"
      (is (nil? (shibi/from-bearer nil)))
      (is (nil? (shibi/from-bearer "")))
      (is (nil? (shibi/from-bearer "!!not-base64!!")))
      (is (nil? (shibi/from-bearer (.encodeToString (java.util.Base64/getEncoder)
                                                    (.getBytes "42" "UTF-8"))))))))
