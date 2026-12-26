(ns dao.sandbox.service-test
  "Tests for backend C, dao.sandbox.service (docs/WEB.md §2C).

  dao.sandbox.pyfront and dao.sandbox.isolation are written by other agents in
  parallel; tests that need them are guarded by a `can-load?` check and print a
  SKIP note instead of failing. Session-level ops that do not need an isolation
  worker also run against a session map built directly from runtime/shibi when
  isolation is absent."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dao.sandbox.runtime :as rt]
            [dao.sandbox.shibi :as shibi]
            [dao.sandbox.service :as svc]))

;; ---------------------------------------------------------------------------
;; dependency guard

(defn- can-load?
  "True when ns-sym can be required (loads it as a side effect)."
  [ns-sym]
  (try (require ns-sym) true (catch Throwable _ false)))

(def ^:private pyfront? (can-load? 'dao.sandbox.pyfront))
(def ^:private isolation? (can-load? 'dao.sandbox.isolation))

(when-not pyfront?
  (println "SKIP service-test eval/run tests -- dao.sandbox.pyfront not on the classpath yet"))
(when-not isolation?
  (println "SKIP service-test worker tests -- dao.sandbox.isolation not on the classpath yet (session ops run against a directly built session map)"))

(defn- skipped [label]
  (println "SKIP" label))

(defn- eval-available? [] (and pyfront? isolation?))

;; ---------------------------------------------------------------------------
;; helpers

(def ^:private T0 1700000000000)

(defn- tmp-dir [label]
  (let [base (or (System/getenv "TMPDIR") "/home/kshen/.hermes/cache/scratch")
        d (io/file base (str "dao-sandbox-service-test-" label "-" (System/nanoTime)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(defn- scoped-token
  "Bearer string for a token scoped to session `id` with `capset`."
  [id capset expires-at]
  (shibi/bearer (shibi/mint {:issuer "dao-sandbox" :grantee id :caps (set capset)
                             :secret svc/secret :expires-at expires-at})))

(defn- fresh-session
  "Create a state with one session; returns [state id bearer].
  Uses op-create when isolation is available, otherwise builds an equivalent
  session map (no worker) directly with runtime/shibi."
  ([] (fresh-session {}))
  ([opts]
   (let [now (long (or (:now opts) (System/currentTimeMillis)))
         nm (or (:name opts) "Untitled")]
     (if isolation?
       (let [[st res] (svc/op-create (svc/initial-state) (assoc opts :name nm :now now))]
         (when-not (= "ok" (:status res))
           (throw (ex-info "op-create failed" res)))
         [st (:id (:data res)) (:token (:data res))])
       (let [id "s1"
             dir (tmp-dir id)
             sbx (rt/create {:name nm :owner id :dir dir :now now
                             :lease-duration-ms (long (or (:lease-duration-ms opts) 600000))
                             :lease-max-tenure-ms (long (or (:lease-max-tenure-ms opts) 86400000))})
             bearer (scoped-token id svc/caps nil)]
         [{:sessions {id {:id id
                          :name nm
                          :token bearer
                          :sandbox sbx
                          :worker nil
                          :worker-opts {:name id :dir dir
                                        :memory-mb 192 :timeout-ms 3000}
                          :created-at now
                          :last-touch now
                          :status "open"
                          :last-result nil
                          :eval-output []}}
           :seq 1}
          id bearer])))))

(defn- session-in [state id]
  (get-in state [:sessions id]))

(defn- first-sub-status
  "Result status of an op called as [state result]."
  [pair]
  (:status (second pair)))

(defn- age-lease
  "Test helper: move a session's lease :lease/renewed-at back to `ts` so the
  next op has to renew it."
  [state id ts]
  (update-in state [:sessions id :sandbox :sandbox/lease-book :leases]
             (fn [leases]
               (into {} (map (fn [[k l]] [k (assoc l :lease/renewed-at ts)]) leases)))))

;; ---------------------------------------------------------------------------
;; constants + initial state

(deftest initial-state-and-constants
  (testing "state shape"
    (is (= {:sessions {} :seq 0} (svc/initial-state))))
  (testing "contract constants"
    (is (= "dao-sandbox-dev-secret" svc/secret))
    (is (= [:sandbox/read :sandbox/eval :sandbox/write :sandbox/snapshot :sandbox/lease]
           svc/caps))))

;; ---------------------------------------------------------------------------
;; auth: allows-bearer?

(deftest allows-bearer-auth
  (let [now (System/currentTimeMillis)
        tok (shibi/mint {:issuer "dao-sandbox" :grantee "s1" :caps (set svc/caps)
                         :secret svc/secret :expires-at nil})
        bearer (shibi/bearer tok)]
    (testing "owner token allows every cap for its own grantee"
      (doseq [cap svc/caps]
        (is (true? (svc/allows-bearer? bearer cap "s1" now)) (name cap))
        (is (true? (svc/allows-bearer? tok cap "s1" now)) (name cap))))
    (testing "string caps are accepted too"
      (is (true? (svc/allows-bearer? bearer "sandbox/read" "s1" now))))
    (testing "wrong grantee is denied"
      (is (false? (svc/allows-bearer? bearer :sandbox/read "s2" now))))
    (testing "missing capability is denied"
      (let [ro (scoped-token "s1" [:sandbox/read] nil)]
        (is (true? (svc/allows-bearer? ro :sandbox/read "s1" now)))
        (is (false? (svc/allows-bearer? ro :sandbox/eval "s1" now)))
        (is (false? (svc/allows-bearer? ro :sandbox/lease "s1" now)))))
    (testing "garbage / nil / wrong-secret bearers are denied"
      (is (false? (svc/allows-bearer? nil :sandbox/read "s1" now)))
      (is (false? (svc/allows-bearer? "" :sandbox/read "s1" now)))
      (is (false? (svc/allows-bearer? "not-base64!!" :sandbox/read "s1" now)))
      (let [forged (shibi/mint {:issuer "dao-sandbox" :grantee "s1" :caps (set svc/caps)
                                :secret "other-secret" :expires-at nil})]
        (is (false? (svc/allows-bearer? (shibi/bearer forged) :sandbox/read "s1" now)))))
    (testing "expired tokens are denied"
      (let [expired (scoped-token "s1" svc/caps (- now 1000))]
        (is (false? (svc/allows-bearer? expired :sandbox/read "s1" now)))
        (is (true? (svc/allows-bearer? expired :sandbox/read "s1" (- now 2000))))))
    (testing "unknown cap keyword is denied"
      (is (false? (svc/allows-bearer? bearer :sandbox/root "s1" now))))))

;; ---------------------------------------------------------------------------
;; create / list / get / summary

(deftest create-session
  (if-not isolation?
    (skipped "create-session")
    (let [[st res] (svc/op-create (svc/initial-state) {:name "Alpha" :now T0})]
      (testing "op-create returns id/name/token"
        (is (= "ok" (:status res)))
        (is (= "s1" (get-in res [:data :id])))
        (is (= "Alpha" (get-in res [:data :name])))
        (is (string? (get-in res [:data :token])))
        (is (= 1 (:seq st)))
        (is (= #{"s1"} (set (keys (:sessions st))))))
      (testing "session map carries the contract keys"
        (let [s (session-in st "s1")]
          (is (= "s1" (:id s)))
          (is (= "Alpha" (:name s)))
          (is (= "open" (:status s)))
          (is (= T0 (:created-at s)))
          (is (= T0 (:last-touch s)))
          (is (= (:token s) (get-in res [:data :token])))
          (is (some? (:sandbox s)))
          (is (some? (:worker s)))
          (is (= 192 (get-in s [:worker-opts :memory-mb])))
          (is (= 3000 (get-in s [:worker-opts :timeout-ms])))
          (testing "lease defaults: 10 min silence window, 24h cap"
            (is (= 600000 (:sandbox/lease-duration-ms (:sandbox s))))
            (is (= 86400000 (:sandbox/lease-max-tenure-ms (:sandbox s)))))))
      (testing "owner token: all caps, grantee = session id"
        (let [tok (shibi/from-bearer (get-in res [:data :token]))]
          (is (some? tok))
          (is (shibi/verify tok svc/secret))
          (is (= "s1" (:token/grantee tok)))
          (is (= (set svc/caps) (:token/caps tok)))
          (is (nil? (:token/expires-at tok)))))
      (testing "second create gets s2 and keeps s1"
        (let [[st2 res2] (svc/op-create st {:name "Beta" :now T0})]
          (is (= "s2" (get-in res2 [:data :id])))
          (is (= 2 (:seq st2)))
          (is (= #{"s1" "s2"} (set (keys (:sessions st2)))))
          (testing "cleanup: stop both workers"
            (is (= "ok" (first-sub-status (svc/op-close st2 "s1" (:token (session-in st2 "s1"))))))
            (is (= "ok" (first-sub-status (svc/op-close st2 "s2" (:token (session-in st2 "s2"))))))))))))

(deftest op-list-sessions
  (testing "empty registry"
    (let [[st res] (svc/op-list (svc/initial-state))]
      (is (= "ok" (:status res)))
      (is (= [] (get-in res [:data :sessions])))
      (is (= (svc/initial-state) st))))

  (testing "lists session fields"
    (let [[st id _] (fresh-session {:name "Listed"})
          [_ res] (svc/op-list st)
          entry (first (get-in res [:data :sessions]))]
      (is (= "ok" (:status res)))
      (is (= 1 (count (get-in res [:data :sessions]))))
      (is (= id (:id entry)))
      (is (= "Listed" (:name entry)))
      (is (= "open" (:status entry)))
      (is (= [] (:files entry)))))

  (if-not isolation?
    (skipped "op-list-sessions ordered ids")
    (let [[st1 _ _] (fresh-session {:name "One"})
          [st2 res2] (svc/op-create st1 {:name "Two" :now T0})
          [_ res] (svc/op-list st2)]
      (testing "ids in order s1, s2"
        (is (= ["s1" "s2"] (mapv :id (get-in res [:data :sessions]))))
        (is (= ["One" "Two"] (mapv :name (get-in res [:data :sessions])))))
      (testing "cleanup"
        (doseq [id ["s1" "s2"]]
          (svc/op-close st2 id (:token (session-in st2 id))))))))

(deftest op-get-and-summary
  (let [[st id bearer] (fresh-session {:name "Get Me"})
        [st2 res] (svc/op-get st id bearer)]
    (testing "op-get shape"
      (is (= "ok" (:status res)))
      (is (= (set [:id :name :status :files :lease :sandbox :functions])
             (set (keys (get-in res [:data :session])))))
      (is (= {} (get-in res [:data :sources])))
      (is (= [] (get-in res [:data :functions])))
      (is (= [] (get-in res [:data :session :functions]))))
    (testing "summary values"
      (let [sum (get-in res [:data :session])]
        (is (= id (:id sum)))
        (is (= "Get Me" (:name sum)))
        (is (= "open" (:status sum)))
        (is (= [] (:files sum)))
        (is (= "granted" (get-in sum [:lease :state])))
        (is (pos? (get-in sum [:lease :remainingMs])))
        (is (<= (get-in sum [:lease :remainingMs]) 600000))
        (is (> (get-in sum [:lease :remainingMs]) 500000))
        (is (= 192 (get-in sum [:sandbox :memoryMb])))
        (is (= 3000 (get-in sum [:sandbox :timeoutMs])))
        (is (string? (get-in sum [:sandbox :mode])))))
    (testing "public summary fn matches (same now)"
      (let [t (System/currentTimeMillis)
            sum (svc/summary (session-in st2 id) t)
            expected (dissoc (get-in res [:data :session]) :functions)]
        (is (= (dissoc expected :lease) (dissoc sum :lease)))
        (is (= (:state (:lease expected)) (:state (:lease sum))))
        (is (<= (Math/abs (- (get-in expected [:lease :remainingMs])
                             (get-in sum [:lease :remainingMs])))
                2000))))
    (testing "unknown session → not_found"
      (let [[_ r] (svc/op-get st "nope" bearer)]
        (is (= "error" (:status r)))
        (is (= "not_found" (:code r)))
        (is (= "no such session" (:error r)))))
    (testing "unauthenticated → denied"
      (let [[_ r] (svc/op-get st id nil)]
        (is (= "denied" (:code r)))
        (is (= "capability denied" (:error r)))))))

;; ---------------------------------------------------------------------------
;; files

(deftest file-ops
  (let [[st id bearer] (fresh-session {:name "Files"})]
    (testing "put-file then get-file"
      (let [[st2 r] (svc/op-put-file st id "main.py" "def square(x): return x * x" bearer)]
        (is (= "ok" (:status r)))
        (is (= {:path "main.py"} (:data r)))
        (let [[_ r2] (svc/op-get-file st2 id "main.py" bearer)]
          (is (= "ok" (:status r2)))
          (is (= "main.py" (get-in r2 [:data :path])))
          (is (= "def square(x): return x * x" (get-in r2 [:data :source]))))
        (let [[_ r3] (svc/op-get st2 id bearer)]
          (is (= ["main.py"] (get-in r3 [:data :session :files])))
          (is (= {"main.py" "def square(x): return x * x"}
                 (get-in r3 [:data :sources])))
          (is (= [{:name "square" :params ["x"]}]
                 (get-in r3 [:data :functions]))))
        (testing "replacing a file updates the source"
          (let [[st3 _] (svc/op-put-file st2 id "main.py" "def square(x): return x + 1" bearer)]
            (is (= "def square(x): return x + 1"
                   (get-in (second (svc/op-get-file st3 id "main.py" bearer)) [:data :source])))))
        (testing "functions op"
          (let [[_ r4] (svc/op-functions st2 id bearer)]
            (is (= [{:name "square" :params ["x"]}] (get-in r4 [:data :functions])))))))
    (testing "missing file → not_found"
      (let [[_ r] (svc/op-get-file st id "nope.py" bearer)]
        (is (= "error" (:status r)))
        (is (= "not_found" (:code r)))))
    (testing "path traversal rejected"
      (doseq [bad ["../evil.py" "/etc/passwd"]]
        (let [[_ r] (svc/op-put-file st id bad "x = 1" bearer)]
          (is (= "error" (:status r)) (str "path " bad)))))
    (testing "blank path rejected"
      (let [[_ r] (svc/op-put-file st id "" "x = 1" bearer)]
        (is (= "error" (:status r)))))))

;; ---------------------------------------------------------------------------
;; completion provider config + SSRF allowlist

(deftest completion-config-allowlist
  (let [[st id bearer] (fresh-session {:name "Config"})]
    (testing "provider must be known"
      (let [[_ r] (svc/op-config-set st id bearer "gpt" nil "k" "m")]
        (is (= "error" (:status r)))))
    (testing "base-url host outside the allowlist is rejected"
      (doseq [url ["http://169.254.169.254/latest" "http://internal.corp:8080"
                   "https://evil.example.com/v1" "ftp://api.openai.com/v1"]]
        (let [[_ r] (svc/op-config-set st id bearer "openai" url "k" "m")]
          (is (= "error" (:status r)) (str "url " url))
          (is (str/includes? (:error r) "not allowed") (str "url " url)))))
    (testing "default or provider-host base-url is accepted"
      (let [[_ r] (svc/op-config-set st id bearer "openai" "https://api.openai.com/v1" "k" "m")]
        (is (= "ok" (:status r)))
        (is (= "openai" (:provider (:config (:data r))))))
      (let [[_ r] (svc/op-config-set st id bearer "openai" nil "k" "m")]
        (is (= "ok" (:status r)))))
    (testing "loopback base-url is accepted for ollama"
      (let [[_ r] (svc/op-config-set st id bearer "ollama" "http://127.0.0.1:11434" nil nil)]
        (is (= "ok" (:status r)))))))

;; ---------------------------------------------------------------------------
;; auth / caps enforcement per op

(deftest caps-enforcement
  (let [[st id owner] (fresh-session {:name "Caps"})
        [st _] (svc/op-put-file st id "main.py" "def f(x): return x + 1" owner)
        ro (scoped-token id [:sandbox/read] nil)
        now (System/currentTimeMillis)]
    (testing "read-only token can read"
      (is (= "ok" (:status (second (svc/op-get st id ro)))))
      (is (= "ok" (:status (second (svc/op-get-file st id "main.py" ro)))))
      (is (= "ok" (:status (second (svc/op-functions st id ro)))))
      (is (= "ok" (:status (second (svc/op-lease st id ro)))))
      (is (= "ok" (:status (second (svc/op-output st id ro)))))
      (is (= "ok" (:status (second (svc/op-snapshots st id ro))))))
    (testing "read-only token cannot write/eval/snapshot/share/renew/close"
      (doseq [[label pair] [["put-file" (svc/op-put-file st id "x.py" "x = 1" ro)]
                            ["eval" (svc/op-eval st id "1 + 1" ro)]
                            ["run" (svc/op-run st id "main.py" ro)]
                            ["snapshot" (svc/op-snapshot st id ro)]
                            ["restore" (svc/op-restore st id "sha256:deadbeef" ro)]
                            ["share" (svc/op-share st id {:caps ["sandbox/read"]} ro)]
                            ["renew" (svc/op-renew st id ro)]
                            ["close" (svc/op-close st id ro)]]]
        (let [r (second pair)]
          (is (= "error" (:status r)) label)
          (is (= "denied" (:code r)) label)
          (is (= "capability denied" (:error r)) label))
        ;; state untouched
        (is (= st (first pair)) label)))
    (testing "token for another grantee is denied"
      (let [other (scoped-token "s99" svc/caps nil)
            [_ r] (svc/op-get st id other)]
        (is (= "denied" (:code r)))))
    (testing "garbage bearer is denied"
      (let [[_ r] (svc/op-put-file st id "x.py" "x = 1" "garbage")]
        (is (= "denied" (:code r)))))
    (testing "expired owner token is denied"
      (let [expired (scoped-token id svc/caps (- now 10))]
        (is (= "denied" (:code (second (svc/op-get st id expired)))))))
    (testing "capability check does not depend on string vs keyword caps in token"
      ;; tokens always hold keywords; a string-capped op still works through norm-cap
      (is (true? (svc/allows-bearer? owner "sandbox/lease" id now))))))

;; ---------------------------------------------------------------------------
;; op-eval / op-run (needs pyfront + isolation)

(deftest eval-assignment-print
  (if-not (eval-available?)
    (skipped "eval-assignment-print")
    (let [[st id bearer] (fresh-session {:name "Eval"})
          [st2 res] (svc/op-eval st id "x = 2\ny = x + 3\nprint(y)\ny" bearer)
          data (:data res)]
      (testing "eval succeeds with value + output"
        (is (= "ok" (:status res)))
        (is (= "ok" (:status data)))
        (is (= 5 (:value data)))
        (is (= "5" (:valueText data)))
        (is (some #{"5"} (:output data)))
        (is (nil? (:error data)))
        (is (number? (:ms data)))
        (is (<= 0 (:ms data))))
      (testing "state records last-result and last-touch"
        (let [s (session-in st2 id)]
          (is (= "ok" (get-in s [:last-result :status])))
          (is (= 5 (get-in s [:last-result :value])))
          (is (= "ok" (get-in s [:last-result :status])))))
      (testing "op-output includes the eval stdout"
        (let [[_ out] (svc/op-output st2 id bearer)]
          (is (some #{"5"} (get-in out [:data :output])))))
      (testing "cleanup"
        (svc/op-close st2 id bearer)))))

(deftest eval-uses-file-defs
  (if-not (eval-available?)
    (skipped "eval-uses-file-defs")
    (let [[st id bearer] (fresh-session {:name "Defs"})
          [st _] (svc/op-put-file st id "main.py" "def square(x): return x * x" bearer)
          [st2 res] (svc/op-eval st id "print(square(6))" bearer)
          [st3 res2] (svc/op-eval st2 id "y = square(4)\ny" bearer)]
      (testing "file def is callable from code"
        (is (= "ok" (get-in res [:data :status])))
        (is (some #{"36"} (get-in res [:data :output]))))
      (testing "def result value"
        (is (= "ok" (get-in res2 [:data :status])))
        (is (= 16 (get-in res2 [:data :value])))
        (is (= "16" (get-in res2 [:data :valueText]))))
      (testing "cleanup"
        (svc/op-close st3 id bearer)))))

(deftest eval-errors-are-status-error-not-op-error
  (if-not (eval-available?)
    (skipped "eval-errors-are-status-error-not-op-error")
    (let [[st id bearer] (fresh-session {:name "Errs"})]
      (testing "syntax error from pyfront"
        (let [[st2 res] (svc/op-eval st id "if True:" bearer)
              data (:data res)]
          (is (= "ok" (:status res)))
          (is (= "error" (:status data)))
          (is (string? (:error data)))
          (is (seq (:error data)))
          (testing "state still open after a compile error"
            (is (= "open" (:status (session-in st2 id)))))))
      (testing "runtime error from the evaluator"
        (let [[_ res] (svc/op-eval st id "nope(1)" bearer)
              data (:data res)]
          (is (= "ok" (:status res)))
          (is (= "error" (:status data)))
          (is (string? (:error data)))))
      (testing "cleanup"
        (svc/op-close st id bearer)))))

(deftest run-file
  (if-not (eval-available?)
    (skipped "run-file")
    (let [[st id bearer] (fresh-session {:name "Run"})
          [st _] (svc/op-put-file st id "main.py" "y = 4\nprint(y)\ny * 2" bearer)
          [st2 res] (svc/op-run st id "main.py" bearer)]
      (testing "run evaluates the file source"
        (is (= "ok" (:status res)))
        (is (= "ok" (get-in res [:data :status])))
        (is (= 8 (get-in res [:data :value])))
        (is (some #{"4"} (get-in res [:data :output]))))
      (testing "run missing file → not_found"
        (let [[_ r] (svc/op-run st2 id "missing.py" bearer)]
          (is (= "error" (:status r)))
          (is (= "not_found" (:code r)))))
      (testing "cleanup"
        (svc/op-close st2 id bearer)))))

;; ---------------------------------------------------------------------------
;; lease: reclaim denies eval, renew, close

(deftest lapsed-lease-denies-eval
  (let [now (System/currentTimeMillis)
        [st id bearer] (fresh-session {:now (- now 10000) :lease-duration-ms 1000})]
    (testing "eval after lease lapsed → sandbox reclaimed"
      (let [[st2 res] (svc/op-eval st id "1 + 1" bearer)]
        (is (= "error" (:status res)))
        (is (= "sandbox reclaimed" (:error res)))
        (testing "session marked reclaimed"
          (is (= "reclaimed" (:status (session-in st2 id))))
          (is (= "reclaimed" (get-in (second (svc/op-get st2 id bearer))
                                     [:data :session :status]))))))
    (testing "put-file after lapse → sandbox reclaimed"
      (let [[st2 res] (svc/op-put-file st id "x.py" "x = 1" bearer)]
        (is (= "sandbox reclaimed" (:error res)))
        (is (= "reclaimed" (:status (session-in st2 id))))))
    (testing "lease op reports reclaimed with 0 remaining"
      (let [[_ res] (svc/op-lease st id bearer)]
        (is (= "ok" (:status res)))
        (is (= "reclaimed" (get-in res [:data :state])))
        (is (= 0 (get-in res [:data :remainingMs])))))))

(deftest renew-lease
  (let [now (System/currentTimeMillis)
        [st id bearer] (fresh-session {:now (- now 1000) :lease-duration-ms 60000})]
    (testing "renew refreshes remainingMs to the full duration"
      (let [[st2 res] (svc/op-renew st id bearer)]
        (is (= "ok" (:status res)))
        (is (= "granted" (get-in res [:data :lease :state])))
        (is (> (get-in res [:data :lease :remainingMs]) 59000))
        (is (<= (get-in res [:data :lease :remainingMs]) 60000))
        (let [[_ l] (svc/op-lease st2 id bearer)]
          (is (= "granted" (get-in l [:data :state])))
          (is (> (get-in l [:data :remainingMs]) 59000)))))
    (testing "renew after lapse errors"
      (let [[st id2 bearer2] (fresh-session {:now (- now 10000) :lease-duration-ms 1000})
            [st2 res] (svc/op-renew st id2 bearer2)]
        (is (= "error" (:status res)))
        (is (= "sandbox reclaimed" (:error res)))
        (is (= "reclaimed" (:status (session-in st2 id2))))))))

(deftest lease-defaults
  (testing "default session lease is 10 minutes of silence with a 24h cap"
    (let [[st id bearer] (fresh-session {:name "Defaults"})
          [_ l] (svc/op-lease st id bearer)
          sbx (:sandbox (session-in st id))]
      (is (= 600000 (:sandbox/lease-duration-ms sbx)))
      (is (= 86400000 (:sandbox/lease-max-tenure-ms sbx)))
      (is (= "granted" (get-in l [:data :state])))
      (is (> (get-in l [:data :remainingMs]) 590000))
      (is (<= (get-in l [:data :remainingMs]) 600000))))
  (testing "explicit values override the defaults"
    (let [[st id _] (fresh-session {:now T0 :lease-duration-ms 1000 :lease-max-tenure-ms 5000})
          sbx (:sandbox (session-in st id))]
      (is (= 1000 (:sandbox/lease-duration-ms sbx)))
      (is (= 5000 (:sandbox/lease-max-tenure-ms sbx))))))

(deftest activity-renewal
  (let [now (System/currentTimeMillis)
        old (- now 300000)]
    (testing "op-put-file renews the lease"
      (let [[st id bearer] (fresh-session {:name "Renew"})
            aged (age-lease st id old)
            [_ l0] (svc/op-lease aged id bearer)
            [st2 r2] (svc/op-put-file aged id "main.py" "def f(x): return x + 1" bearer)
            [_ l1] (svc/op-lease st2 id bearer)]
        (is (= "granted" (get-in l0 [:data :state])))
        (is (< (get-in l0 [:data :remainingMs]) 400000))
        (is (= "ok" (:status r2)))
        (is (= "granted" (get-in l1 [:data :state])))
        (is (> (get-in l1 [:data :remainingMs]) 590000))
        (testing "op-snapshot renews the lease"
          (let [aged2 (age-lease st2 id old)
                [st3 snap] (svc/op-snapshot aged2 id bearer)
                [_ l2] (svc/op-lease st3 id bearer)
                h (get-in snap [:data :hash])]
            (is (= "ok" (:status snap)))
            (is (string? h))
            (is (> (get-in l2 [:data :remainingMs]) 590000))
            (testing "op-restore renews the lease"
              (let [aged3 (age-lease st3 id old)
                    [st4 r] (svc/op-restore aged3 id h bearer)
                    [_ l3] (svc/op-lease st4 id bearer)]
                (is (= "ok" (:status r)))
                (is (> (get-in l3 [:data :remainingMs]) 590000))))))))
    (testing "op-eval and op-run renew the lease"
      (if-not (eval-available?)
        (skipped "activity-renewal eval/run")
        (let [[st id bearer] (fresh-session {:name "RenewEval"})
              aged (age-lease st id old)
              [st2 er] (svc/op-eval aged id "1 + 1" bearer)
              [_ l1] (svc/op-lease st2 id bearer)]
          (is (= "ok" (get-in er [:data :status])))
          (is (= 2 (get-in er [:data :value])))
          (is (> (get-in l1 [:data :remainingMs]) 590000))
          (let [sbx' (rt/put-file (:sandbox (session-in st2 id)) "main.py" "2 + 2")
                st3 (assoc-in st2 [:sessions id :sandbox] sbx')
                aged2 (age-lease st3 id old)
                [st4 rr] (svc/op-run aged2 id "main.py" bearer)
                [_ l2] (svc/op-lease st4 id bearer)]
            (is (= "ok" (get-in rr [:data :status])))
            (is (= 4 (get-in rr [:data :value])))
            (is (> (get-in l2 [:data :remainingMs]) 590000))))))))

(deftest close-session
  (let [[st id bearer] (fresh-session {:name "Close"})
        [st _] (svc/op-put-file st id "main.py" "x = 1" bearer)
        worker (when isolation? (get-in st [:sessions id :worker]))
        [st2 res] (svc/op-close st id bearer)]
    (testing "close returns closed:true and sets status closed"
      (is (= "ok" (:status res)))
      (is (= {:closed true} (:data res)))
      (is (= "closed" (:status (session-in st2 id))))
      (is (nil? (get-in st2 [:sessions id :worker]))))
    (when isolation?
      (testing "runtime worker stopped"
        (is (some? worker))
        (is (false? ((requiring-resolve 'dao.sandbox.isolation/alive?) worker)))))
    (testing "summary after close"
      (let [[_ g] (svc/op-get st2 id bearer)
            sum (get-in g [:data :session])]
        (is (= "closed" (:status sum)))
        (is (= "reclaimed" (get-in sum [:lease :state])))
        (is (= 0 (get-in sum [:lease :remainingMs])))
        (is (= "stopped" (get-in sum [:sandbox :mode])))))
    (testing "mutating ops on a closed session are denied"
      (is (= "sandbox closed" (:error (second (svc/op-eval st2 id "1 + 1" bearer)))))
      (is (= "sandbox closed" (:error (second (svc/op-put-file st2 id "y.py" "y = 1" bearer)))))
      (is (= "sandbox closed" (:error (second (svc/op-snapshot st2 id bearer)))))
      (is (= "sandbox closed" (:error (second (svc/op-renew st2 id bearer))))))
    (testing "close is idempotent"
      (let [[st3 res3] (svc/op-close st2 id bearer)]
        (is (= "ok" (:status res3)))
        (is (= {:closed true} (:data res3)))
        (is (= st2 st3))))
    (testing "reads still work after close"
      (is (= "ok" (:status (second (svc/op-get st2 id bearer)))))
      (is (= "ok" (:status (second (svc/op-get-file st2 id "main.py" bearer)))))
      (is (= "ok" (:status (second (svc/op-output st2 id bearer))))))))

;; ---------------------------------------------------------------------------
;; snapshots

(deftest snapshot-list-restore
  (let [[st id bearer] (fresh-session {:name "Snaps"})]
    (testing "snapshot on a fresh session"
      (let [[st2 res] (svc/op-snapshot st id bearer)]
        (is (= "ok" (:status res)))
        (let [h (get-in res [:data :hash])
              sz (get-in res [:data :size])]
          (is (string? h))
          (is (str/starts-with? h "sha256:"))
          (is (pos? sz))
          (testing "snapshots lists it"
            (let [[_ l] (svc/op-snapshots st2 id bearer)
                  snaps (get-in l [:data :snapshots])]
              (is (= 1 (count snaps)))
              (is (= h (:hash (first snaps))))
              (is (= sz (:size (first snaps))))
              (is (number? (:at (first snaps))))))
          (testing "restore round trip"
            (let [[_ r] (svc/op-restore st2 id h bearer)]
              (is (= "ok" (:status r)))
              (is (= {:restored true :hash h} (:data r))))))))
    (testing "snapshot of a file-bearing session"
      (let [[st2 _] (svc/op-put-file st id "main.py" "def f(x): return x + 1" bearer)
            [st3 snap] (svc/op-snapshot st2 id bearer)
            h (get-in snap [:data :hash])]
        (is (= "ok" (:status snap)))
        (let [[st4 r] (svc/op-restore st3 id h bearer)]
          (is (= "ok" (:status r)))
          (is (= true (get-in r [:data :restored])))
          (testing "restored files come from the snapshot program"
            (let [[_ g] (svc/op-get st4 id bearer)]
              (is (seq (get-in g [:data :session :files]))))))))
    (testing "restore unknown hash → error"
      (let [[_ r] (svc/op-restore st id (str "sha256:" (apply str (repeat 64 "0"))) bearer)]
        (is (= "error" (:status r)))
        (is (string? (:error r)))))
    (testing "snapshots op requires read cap"
      (is (= "denied" (:code (second (svc/op-snapshots st id nil))))))
    (testing "cleanup"
      (svc/op-close st id bearer))))

;; ---------------------------------------------------------------------------
;; share scoping

(deftest share-attenuates
  (let [[st id owner] (fresh-session {:name "Share"})
        [st _] (svc/op-put-file st id "main.py" "x = 1" owner)
        t0 (System/currentTimeMillis)
        [st2 res] (svc/op-share st id {:caps ["sandbox/read"] :ttl-seconds 3600} owner)
        t1 (System/currentTimeMillis)
        shared (get-in res [:data :token])
        tok (shibi/from-bearer shared)]
    (testing "share result"
      (is (= "ok" (:status res)))
      (is (string? shared))
      (is (= ["sandbox/read"] (get-in res [:data :caps]))))
    (testing "shared token is scoped to the session, read only, with expiry"
      (is (shibi/verify tok svc/secret))
      (is (= id (:token/grantee tok)))
      (is (= #{:sandbox/read} (:token/caps tok)))
      (is (some? (:token/expires-at tok)))
      (is (<= (+ t0 (* 1000 3600)) (:token/expires-at tok)))
      (is (>= (+ t1 (* 1000 3600)) (:token/expires-at tok))))
    (testing "shared token can read"
      (is (= "ok" (:status (second (svc/op-get st2 id shared)))))
      (is (= "ok" (:status (second (svc/op-get-file st2 id "main.py" shared)))))
      (is (= "ok" (:status (second (svc/op-lease st2 id shared))))))
    (testing "shared token cannot eval/write/share/close"
      (doseq [[label pair] [["eval" (svc/op-eval st2 id "1 + 1" shared)]
                            ["run" (svc/op-run st2 id "main.py" shared)]
                            ["put-file" (svc/op-put-file st2 id "y.py" "y = 1" shared)]
                            ["snapshot" (svc/op-snapshot st2 id shared)]
                            ["share" (svc/op-share st2 id {:caps ["sandbox/read"]} shared)]
                            ["renew" (svc/op-renew st2 id shared)]
                            ["close" (svc/op-close st2 id shared)]]]
        (is (= "denied" (:code (second pair))) label)))
    (testing "shared token is bound to its grantee"
      (is (false? (svc/allows-bearer? shared :sandbox/read "s99" (System/currentTimeMillis)))))
    (testing "attenuate with eval+read caps"
      (let [[_ r] (svc/op-share st2 id {:caps ["sandbox/read" "sandbox/eval"] :ttl-seconds 60} owner)
            t (shibi/from-bearer (get-in r [:data :token]))]
        (is (= "ok" (:status r)))
        (is (= #{:sandbox/read :sandbox/eval} (:token/caps t)))
        (is (true? (svc/allows-bearer? (get-in r [:data :token]) :sandbox/eval id
                                       (System/currentTimeMillis))))
        (is (false? (svc/allows-bearer? (get-in r [:data :token]) :sandbox/write id
                                        (System/currentTimeMillis))))))
    (testing "share defaults to read-only and no expiry"
      (let [[_ r] (svc/op-share st2 id {} owner)
            t (shibi/from-bearer (get-in r [:data :token]))]
        (is (= "ok" (:status r)))
        (is (= ["sandbox/read"] (get-in r [:data :caps])))
        (is (= #{:sandbox/read} (:token/caps t)))
        (is (nil? (:token/expires-at t)))))
    (testing "unknown cap is rejected"
      (let [[_ r] (svc/op-share st2 id {:caps ["sandbox/root"]} owner)]
        (is (= "error" (:status r)))
        (is (str/includes? (:error r) "unknown capability"))))
    (testing "cannot widen beyond the presented token"
      ;; a token that holds only :sandbox/lease (grantee = id) asks for read
      (let [lease-only (scoped-token id [:sandbox/lease] nil)
            [_ r] (svc/op-share st2 id {:caps ["sandbox/read"]} lease-only)]
        (is (= "error" (:status r)))
        (is (str/includes? (:error r) "beyond"))))
    (testing "share requires lease cap"
      (let [ro (scoped-token id [:sandbox/read] nil)]
        (is (= "denied" (:code (second (svc/op-share st2 id {:caps ["sandbox/read"]} ro)))))))
    (testing "cleanup"
      (svc/op-close st2 id owner))))

;; ---------------------------------------------------------------------------
;; sweeper

(deftest sweep-reclaims-dead-leases
  (let [[st id bearer] (fresh-session {:now T0 :lease-duration-ms 1000})]
    (testing "still alive before the lease lapses"
      (let [st' (svc/sweep! st (+ T0 500))]
        (is (= "open" (:status (session-in st' id))))))
    (testing "dead lease is reclaimed"
      (let [st' (svc/sweep! st (+ T0 5000))
            s (session-in st' id)]
        (is (= "reclaimed" (:status s)))
        (is (nil? (:worker s)))
        (is (= :closed (:sandbox/status (:sandbox s))))
        (testing "eval is denied afterwards"
          (let [[st'' r] (svc/op-eval st' id "1 + 1" bearer)]
            (is (= "error" (:status r)))
            (is (= "sandbox reclaimed" (:error r)))))
        (testing "summary reports reclaimed / 0 remaining"
          (let [[_ g] (svc/op-get st' id bearer)
                sum (get-in g [:data :session])]
            (is (= "reclaimed" (:status sum)))
            (is (= "reclaimed" (get-in sum [:lease :state])))
            (is (= 0 (get-in sum [:lease :remainingMs])))))
        (testing "sweeping again is a no-op"
          (is (= st' (svc/sweep! st' (+ T0 9000)))))))
    (testing "live sessions are untouched"
      (let [[st live-id _] (fresh-session {:now T0 :lease-duration-ms 60000})
            st' (svc/sweep! st (+ T0 5000))
            s' (session-in st' live-id)]
        (is (= "open" (:status s')))
        (is (= "granted" (get-in (svc/summary s' (+ T0 5000)) [:lease :state])))))))

(deftest sweep-stops-worker
  (if-not isolation?
    (skipped "sweep-stops-worker")
    (let [[st id _] (fresh-session {:now T0 :lease-duration-ms 1000})
          worker (get-in st [:sessions id :worker])
          alive? (requiring-resolve 'dao.sandbox.isolation/alive?)]
      (testing "worker alive before sweep"
        (is (some? worker))
        (is (true? (alive? worker))))
      (let [st' (svc/sweep! st (+ T0 5000))]
        (testing "worker stopped by sweep"
          (is (false? (alive? worker)))
          (is (nil? (get-in st' [:sessions id :worker])))
          (is (= "reclaimed" (get-in st' [:sessions id :status]))))))))

(deftest start-sweeper-reclaims-in-background
  (let [now (System/currentTimeMillis)
        [st id _] (fresh-session {:now (- now 60000) :lease-duration-ms 1000})
        a (atom st)
        stop (svc/start-sweeper! a 40)]
    (try
      (testing "sweeper flips the dead session to reclaimed"
        (let [deadline (+ (System/currentTimeMillis) 4000)]
          (loop []
            (when (and (not= "reclaimed" (:status (session-in @a id)))
                       (< (System/currentTimeMillis) deadline))
              (Thread/sleep 25)
              (recur)))
          (is (= "reclaimed" (:status (session-in @a id))))))
      (finally
        (is (nil? (stop)))
        (testing "stop-fn is idempotent"
          (is (nil? (stop))))))
    (testing "after stop, state stays stable"
      (let [before @a]
        (Thread/sleep 150)
        (is (= before @a))))))

(defn- fake-terminal-session
  "A session map with a fake container: :python-name set, :python-active true."
  [id token]
  (merge {:id id :name "Untitled" :token token
          :python-name "dao-py-00000000-0000-0000-0000-000000000000"
          :python-active true
          :python-packages ["already==1.0"]
          :sandbox nil :worker nil :worker-opts {}
          :created-at T0 :last-touch T0 :status "open"
          :last-result nil :eval-output []}))

(defn- term-state
  "State with one open, container-backed session and its owner token."
  []
  (let [id "t1"
        tok (scoped-token id svc/caps nil)]
    [{:sessions {id (fake-terminal-session id tok)} :seq 1} id tok]))

(def ^:private term? (try (require 'dao.sandbox.term) true (catch Throwable _ false)))

(when-not term?
  (println "SKIP service-test terminal success-path assertions -- dao.sandbox.term not on the classpath yet"))

(deftest terminal-ops
  (testing "no session -> not_found"
    (let [[_ r] (svc/op-terminal (svc/initial-state) "nope" "ls" "/work" nil)]
      (is (= "error" (:status r)))
      (is (= "not_found" (:code r))))
    (let [[_ r] (svc/op-install-packages (svc/initial-state) "nope" ["x"] nil)]
      (is (= "error" (:status r)))
      (is (= "not_found" (:code r)))))

  (testing "cap :sandbox/eval denied without a token"
    (let [[st id _] (term-state)
          [_ r] (svc/op-terminal st id "ls" "/work" nil)
          [_ r2] (svc/op-install-packages st id ["colorama==0.4.6"] nil)]
      (is (= "error" (:status r)))
      (is (= "capability denied" (:error r)))
      (is (= "denied" (:code r)))
      (is (= "denied" (:code r2)))
      (is (= "capability denied" (:error r2))))
    (testing "a read-only token is also denied"
      (let [[st id _] (term-state)
            ro (scoped-token id [:sandbox/read] nil)
            [_ r] (svc/op-terminal st id "ls" "/work" ro)]
        (is (= "denied" (:code r))))))

  (testing "eval cap accepted when a token is present, but no container yet"
    (let [[st id tok] (term-state)
          shared (scoped-token id [:sandbox/eval] nil)]
      (is (some? tok))
      ;; a session that never ran (:python-active false) refuses with the message
      (let [st2 (assoc-in st [:sessions id :python-active] false)
            [_ r2] (svc/op-terminal st2 id "ls" "/work" tok)]
        (is (= "error" (:status r2)))
        (is (= "run a Python file first to start the sandbox" (:error r2))))
      ;; and a session that never had :python-name refuses the same way
      (let [st3 (update-in st [:sessions id] dissoc :python-name)
            [_ r3] (svc/op-terminal st3 id "ls" "/work" tok)
            [_ r4] (svc/op-install-packages st3 id ["colorama==0.4.6"] tok)]
        (is (= "run a Python file first to start the sandbox" (:error r3)))
        (is (= "run a Python file first to start the sandbox" (:error r4))))
      ;; the eval-scoped token is not refused for lack of capability
      (let [st2 (assoc-in st [:sessions id :python-active] false)
            [_ r5] (svc/op-terminal st2 id "ls" "/work" shared)]
        (is (not= "capability denied" (:error r5)))
        (is (= "run a Python file first to start the sandbox" (:error r5))))))

  (testing "blank command / empty packages are refused before the controller"
    (let [[st id tok] (term-state)
          [_ r] (svc/op-terminal st id "" "/work" tok)
          [_ r2] (svc/op-install-packages st id [] tok)]
      (is (= "error" (:status r)))
      (is (= "command is required" (:error r)))
      (is (= "error" (:status r2)))
      (is (= "packages is required" (:error r2)))))

  (testing "success path via with-redefs on dao.sandbox.term"
    (if-not term?
      (skipped "terminal-ops success path -- dao.sandbox.term not on the classpath yet")
      (let [exec-req (atom nil)
            inst-req (atom nil)
            [st id tok] (term-state)]
        (is (some? (requiring-resolve 'dao.sandbox.term/exec!)))
        (is (some? (requiring-resolve 'dao.sandbox.term/install!)))
        (with-redefs [dao.sandbox.term/exec!
                      (fn [req]
                        (reset! exec-req req)
                        {:status :ok :stdout "hi\n" :stderr "" :exit-code 0
                         :cwd "/work/sub" :timed-out false :ms 12 :error nil})
                      dao.sandbox.term/install!
                      (fn [req]
                        (reset! inst-req req)
                        {:status :ok :packages ["colorama==0.4.6"]
                         :installed ["colorama==0.4.6"] :stdout ""
                         :exit-code 0 :error nil})]
          (testing "op-terminal ok: exec! called, cwd persisted, last-touch bumped"
            (let [[st' r] (svc/op-terminal st id "echo hi" "/work" tok)
                  s' (session-in st' id)]
              (is (= "ok" (:status r)))
              (is (= {:name "dao-py-00000000-0000-0000-0000-000000000000"
                      :command "echo hi" :cwd "/work" :timeout 15}
                     @exec-req))
              (is (= "hi\n" (get-in r [:data :stdout])))
              (is (= 0 (get-in r [:data :exitCode])))
              (is (= "/work/sub" (get-in r [:data :cwd])))
              (is (= false (get-in r [:data :timedOut])))
              (is (= 12 (get-in r [:data :ms])))
              (is (= "/work/sub" (:term-cwd s')))
              (is (>= (long (:last-touch s')) (long (:last-touch (session-in st id)))))
              (is (= "open" (:status s')))))
          (testing "op-terminal error result: error map with data, cwd unchanged"
            (let [[st' r] (with-redefs [dao.sandbox.term/exec!
                                        (fn [_] {:status :error
                                                 :error "command not allowed: vim"
                                                 :exit-code 126 :cwd "/work/sub"})]
                            (svc/op-terminal st id "vim x" "/work/sub" tok))]
              (is (= "error" (:status r)))
              (is (= "command not allowed: vim" (:error r)))
              (is (= 126 (get-in r [:data :exitCode])))
              (is (= "/work/sub" (get-in r [:data :cwd])))
              (is (nil? (:term-cwd (session-in st' id))))))
          (testing "op-install-packages ok: packages recorded (deduped) + last-touch bumped"
            (let [[st' r] (svc/op-install-packages st id ["colorama==0.4.6"] tok)
                  s' (session-in st' id)]
              (is (= "ok" (:status r)))
              (is (= {:name "dao-py-00000000-0000-0000-0000-000000000000"
                      :packages ["colorama==0.4.6"]}
                     @inst-req))
              (is (= ["colorama==0.4.6"] (get-in r [:data :installed])))
              (is (= 0 (get-in r [:data :exitCode])))
              (is (= ["already==1.0" "colorama==0.4.6"] (:python-packages s')))
              (is (>= (long (:last-touch s')) (long (:last-touch (session-in st id)))))))
          (testing "op-install-packages error: no packages recorded"
            (let [[st' r] (with-redefs [dao.sandbox.term/install!
                                        (fn [_] {:status :error
                                                 :error "no matching distribution"
                                                 :exit-code 1 :packages []})]
                            (svc/op-install-packages st id ["nope-xyz"] tok))]
              (is (= "error" (:status r)))
              (is (= "no matching distribution" (:error r)))
              (is (= ["already==1.0"] (:python-packages (session-in st' id)))))))))

  (testing "op-terminal never throws with a fake container name and no Docker"
    (if (try (require 'dao.sandbox.term) true (catch Throwable _ false))
      (let [[st id tok] (term-state)
            st' (assoc-in st [:sessions id :python-name]
                          "dao-py-00000000-0000-0000-0000-000000000000")
            res (try (svc/op-terminal st' id "ls /work" "/work" tok)
                     (catch Throwable t {:threw t}))]
        (is (not (:threw (second res))) "op-terminal threw")
        (let [r (second res)]
          (is (contains? #{"ok" "error"} (:status r)))
          (is (or (= "ok" (:status r))
                  (string? (:error r))))))
      (skipped "terminal-ops no-docker clean error -- dao.sandbox.term not on the classpath yet")))))
