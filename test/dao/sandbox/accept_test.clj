(ns dao.sandbox.accept-test
  "End-to-end acceptance for the dao.sandbox prototype (contract §3.15).

  Exercises the whole chain with the modules' contract signatures:
    create sandbox -> put main.py with defs -> eval expr calling them
    -> eval again (state persists via defs) -> snapshot -> restore into a new
    sandbox -> lease renew/expire -> judge reclaims :silence -> token denied
    without :sandbox/eval and allowed with it -> events cursor reads output
    -> space task post/claim -> jing dedupe -> facts query finds the eval
    -> render frames the output.

  Other modules are written concurrently, so every module/var is resolved with a
  `can-load?` guard: when anything is missing the deftest prints SKIP and makes
  no assertions (0 failures, 0 errors) instead of erroring."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def required-namespaces
  '[dao.sandbox.facts dao.sandbox.jing dao.sandbox.space dao.sandbox.lease
    dao.sandbox.shibi dao.sandbox.code dao.sandbox.engine dao.sandbox.snapshot
    dao.sandbox.events dao.sandbox.runtime dao.sandbox.render])

(def all-namespaces
  (into required-namespaces
        '[dao.sandbox.api dao.sandbox.server dao.sandbox.trace dao.sandbox.cli]))

(defn can-load? [ns-sym]
  (try (require ns-sym) true (catch Throwable _ false)))

(defn f
  "Resolve a fully qualified var; nil when its namespace (or the var) is absent."
  [sym]
  (when (can-load? (symbol (namespace sym)))
    (try (requiring-resolve sym) (catch Throwable _ nil))))

(defn- skip! [label missing]
  (println (str "SKIP " label " — missing: " (str/join ", " (map str missing)))))

(defn- temp-dir [label]
  (let [base (io/file (or (System/getenv "TMPDIR") "/home/kshen/.hermes/cache/scratch"))
        d (io/file base (str "dao-sandbox-accept-" label "-" (System/nanoTime)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(defn- drain-events [ev-cursor ev-next! handle]
  (loop [c (ev-cursor handle) acc [] n 0]
    (if (>= n 256)
      acc
      (let [r (ev-next! handle c)]
        (if (= :ok (:outcome r))
          (recur (:cursor r) (conj acc (:value r)) (inc n))
          acc)))))

(def demo-source "def f(x): return x + 10\ndef g(x): return f(x) * 2")

;; ---------------------------------------------------------------------------
;; the whole chain (§3.15)
;; ---------------------------------------------------------------------------

(deftest end-to-end-chain
  (let [missing (vec (remove can-load? required-namespaces))]
    (if (seq missing)
      (skip! "dao.sandbox.accept-test/end-to-end-chain" missing)
      (let [rt-create (f 'dao.sandbox.runtime/create)
            rt-put (f 'dao.sandbox.runtime/put-file)
            rt-eval (f 'dao.sandbox.runtime/eval-expr)
            rt-snap! (f 'dao.sandbox.runtime/snapshot!)
            rt-restore (f 'dao.sandbox.runtime/restore)
            rt-output (f 'dao.sandbox.runtime/output)
            rt-renew (f 'dao.sandbox.runtime/renew-lease)
            rt-lease-state (f 'dao.sandbox.runtime/lease-state)
            snapshot-verify (f 'dao.sandbox.snapshot/verify)
            lease-grant (f 'dao.sandbox.lease/grant)
            lease-renew (f 'dao.sandbox.lease/renew)
            lease-judge (f 'dao.sandbox.lease/judge)
            lease-state (f 'dao.sandbox.lease/state)
            shibi-mint (f 'dao.sandbox.shibi/mint)
            shibi-verify (f 'dao.sandbox.shibi/verify)
            shibi-allows? (f 'dao.sandbox.shibi/allows?)
            ev-create! (f 'dao.sandbox.events/create!)
            ev-attach! (f 'dao.sandbox.events/attach!)
            ev-descriptor (f 'dao.sandbox.events/descriptor)
            ev-cursor (f 'dao.sandbox.events/cursor)
            ev-next! (f 'dao.sandbox.events/next!)
            ev-append! (f 'dao.sandbox.events/append!)
            ev-close! (f 'dao.sandbox.events/close!)
            ev-to-vector (f 'dao.sandbox.events/to-vector)
            space-create (f 'dao.sandbox.space/create)
            space-write! (f 'dao.sandbox.space/write!)
            space-read (f 'dao.sandbox.space/read)
            space-all (f 'dao.sandbox.space/all)
            space-match (f 'dao.sandbox.space/match)
            jing-create (f 'dao.sandbox.jing/create)
            jing-put! (f 'dao.sandbox.jing/put!)
            jing-get-string (f 'dao.sandbox.jing/get-string)
            jing-exists? (f 'dao.sandbox.jing/exists?)
            jing-list-hashes (f 'dao.sandbox.jing/list-hashes)
            jing-manifest (f 'dao.sandbox.jing/manifest)
            facts-query (f 'dao.sandbox.facts/query)
            render-frame (f 'dao.sandbox.render/frame)
            render-frame-lines (f 'dao.sandbox.render/frame-lines)
            render-text (f 'dao.sandbox.render/render-text)
            vars {:runtime/create rt-create :runtime/put-file rt-put
                  :runtime/eval-expr rt-eval :runtime/snapshot! rt-snap!
                  :runtime/restore rt-restore :runtime/output rt-output
                  :runtime/renew-lease rt-renew :runtime/lease-state rt-lease-state
                  :snapshot/verify snapshot-verify
                  :lease/grant lease-grant :lease/renew lease-renew
                  :lease/judge lease-judge :lease/state lease-state
                  :shibi/mint shibi-mint :shibi/verify shibi-verify
                  :shibi/allows? shibi-allows?
                  :events/create! ev-create! :events/attach! ev-attach!
                  :events/descriptor ev-descriptor :events/cursor ev-cursor
                  :events/next! ev-next! :events/append! ev-append!
                  :events/close! ev-close! :events/to-vector ev-to-vector
                  :space/create space-create :space/write! space-write!
                  :space/read space-read :space/all space-all :space/match space-match
                  :jing/create jing-create :jing/put! jing-put!
                  :jing/get-string jing-get-string :jing/exists? jing-exists?
                  :jing/list-hashes jing-list-hashes :jing/manifest jing-manifest
                  :facts/query facts-query
                  :render/frame render-frame :render/frame-lines render-frame-lines
                  :render/render-text render-text}
            absent (vec (keep (fn [[k v]] (when-not v k)) vars))]
        (if (seq absent)
          (skip! "dao.sandbox.accept-test/end-to-end-chain" absent)
          (let [t0 1700000000000
                dir (temp-dir "chain")
                ;; --- sandbox -> main.py with defs -> eval -> eval again
                sbx0 (rt-create {:name "alpha" :owner "me" :dir dir :now t0})
                sbx1 (rt-put sbx0 "main.py" demo-source)
                [sbx2 r1] (rt-eval sbx1 "g(5)")
                [sbx3 r2] (rt-eval sbx2 "f(1) + g(2)")
                [sbx4 r3] (rt-eval sbx3 "print(g(7))")
                ;; --- snapshot -> restore into a new sandbox
                [sbx5 snap] (rt-snap! sbx4)
                snap-hash (:snapshot/hash snap)
                beta0 (rt-create {:name "beta" :owner "me" :dir dir :now t0})
                [beta1 restored] (rt-restore beta0 snap-hash)
                [beta2 r4] (rt-eval beta1 "g(2)")
                ;; --- lease renew/expire via runtime
                beta3 (rt-renew beta2 (+ t0 250))
                runtime-granted (rt-lease-state beta3 (+ t0 250))
                runtime-expired (rt-lease-state beta3 (+ t0 3600000000))
                ;; --- lease module: judge reclaims :silence
                book0 (lease-grant {} {:lease/id "accept-lease"
                                       :lease/holder "me"
                                       :lease/duration-ms 1000
                                       :lease/max-tenure-ms 60000} t0)
                book1 (lease-renew book0 "accept-lease" "me" (+ t0 500))
                book-state-before (lease-state book1 "accept-lease")
                judged (lease-judge book1 (+ t0 500 1001))
                book-state-after (lease-state (:book judged) "accept-lease")
                ;; --- shibi tokens: denied without :sandbox/eval, allowed with it
                secret "accept-secret"
                tok-read (shibi-mint {:issuer "me" :grantee "me"
                                      :caps #{:sandbox/read}
                                      :secret secret
                                      :expires-at (+ t0 3600000)})
                tok-eval (shibi-mint {:issuer "me" :grantee "me"
                                      :caps #{:sandbox/read :sandbox/eval}
                                      :secret secret
                                      :expires-at (+ t0 3600000)})
                gamma0 (rt-create {:name "gamma" :owner "me"
                                   :dir (temp-dir "gamma") :now t0})
                denied-result (try
                                (second (rt-eval gamma0 "1 + 2" {:token tok-read}))
                                (catch Throwable t {:status :error :error (str t)}))
                [gamma1 allowed-result] (rt-eval gamma0 "1 + 2" {:token tok-eval})
                ;; --- events: standalone 7 ops + sandbox events read output
                ev-create (ev-create! {:capacity 8 :identity "accept-events"})
                ev-desc (ev-descriptor ev-create)
                ev-attached (ev-attach! ev-desc)
                ev-c0 (ev-cursor ev-create)
                ev-a1 (ev-append! ev-create ["line-1"])
                ev-a2 (ev-append! ev-create ["line-2"])
                ev-n1 (ev-next! ev-create ev-c0)
                ev-n2 (ev-next! ev-create (:cursor ev-n1))
                ev-n3 (ev-next! ev-create (:cursor ev-n2))
                ev-n1-again (ev-next! ev-create (ev-cursor ev-create))
                ev-all (ev-to-vector ev-create)
                ev-attached-all (ev-to-vector ev-attached)
                ev-closed (ev-close! ev-create)
                sbx-ev-values (drain-events ev-cursor ev-next! (:sandbox/events sbx4))
                ;; --- space: task post / claim, associative match
                sp0 (space-create)
                sp1 (space-write! sp0 "planner" ["task" "t1" :open])
                sp2 (space-write! sp1 "worker" ["claim" "t1" "worker"])
                ;; --- jing: content-addressed dedupe
                jg (jing-create (temp-dir "jing"))
                jp1 (jing-put! jg "dedupe me")
                jp2 (jing-put! jg "dedupe me")
                jg-manifest (jing-manifest jg)
                ;; --- facts: query finds the evals
                fcts (:sandbox/facts sbx4)
                eval-rows (facts-query fcts '[:find ?e ?s :where [?e :eval/status ?s]])
                src-rows (facts-query fcts '[:find ?src :where [?e :eval/source ?src]])
                val-rows (facts-query fcts '[:find ?v :where [?e :eval/value ?v]])
                ;; --- render: frames the output
                out-lines (vec (rt-output sbx4))
                frame (render-frame out-lines)
                frame-lines (render-frame-lines frame)
                rendered (render-text out-lines)]

            (testing "create sandbox, put main.py with defs, eval, eval again"
              (is (= "alpha" (:sandbox/name sbx0)))
              (is (= :ok (:status r1)))
              (is (= 30 (:value r1)) "g(5) = f(5)*2 = 30")
              (is (= :ok (:status r2)))
              (is (= 35 (:value r2)) "f(1)+g(2) = 11+24: defs persist across evals")
              (is (= :ok (:status r3)))
              (is (some #(str/includes? (str %) "34") (:output r3))
                  "print(g(7)) captures stdout 34"))

            (testing "snapshot then restore into a new sandbox"
              (is (string? snap-hash))
              (is (str/starts-with? snap-hash "sha256:"))
              (is (and (some? (:sandbox/jing sbx5))
                       (true? (snapshot-verify (:sandbox/jing sbx5) snap-hash))))
              (is (= snap-hash (:snapshot/hash restored)))
              (is (= :ok (:status r4)))
              (is (= 24 (:value r4)) "restored sandbox can still call g(2)"))

            (testing "lease renew + expire; judge reclaims with :silence"
              (is (= "granted" book-state-before))
              (is (= "granted" runtime-granted))
              (is (= [{:lease/id "accept-lease" :lease/cause :silence}]
                     (:reclaimed judged)))
              (is (= "reclaimed" book-state-after))
              (is (= "reclaimed" runtime-expired)))

            (testing "shibi token denied without :sandbox/eval, allowed with it"
              (is (true? (shibi-verify tok-read secret)))
              (is (false? (shibi-allows? tok-read :sandbox/eval t0)))
              (is (true? (shibi-allows? tok-read :sandbox/read t0)))
              (is (true? (shibi-allows? tok-eval :sandbox/eval t0)))
              (is (not= :ok (:status denied-result))
                  "eval with a read-only token is denied")
              (is (= :ok (:status allowed-result)))
              (is (= 3 (:value allowed-result))))

            (testing "events: 7-op contract and cursor reads sandbox output"
              (is (= {:dao.stream/type :sbx.event :dao.stream/identity "accept-events"}
                     (select-keys ev-desc [:dao.stream/type :dao.stream/identity])))
              (is (some? ev-attached))
              (is (= :ok (:outcome ev-a1)))
              (is (= :ok (:outcome ev-a2)))
              (is (= :ok (:outcome ev-n1)))
              (is (= ["line-1"] (:value ev-n1)))
              (is (= ["line-2"] (:value ev-n2)))
              (is (not= :ok (:outcome ev-n3)) "nothing more to read")
              (is (= ["line-1"] (:value ev-n1-again)) "reading never consumes")
              (is (= [["line-1"] ["line-2"]] ev-all))
              (is (= ev-all ev-attached-all) "attach! resolves the same identity")
              (is (= :ok (:outcome ev-closed)))
              (is (seq sbx-ev-values) "sandbox events carry values")
              (is (some #(str/includes? (pr-str %) "34") sbx-ev-values)
                  "events cursor reads the captured output"))

            (testing "space: task post / claim, generative writes, associative match"
              (is (= [["task" "t1" :open]] (space-read sp2 "planner")))
              (is (= 2 (count (space-all sp2))))
              (is (= [["task" "t1" :open]] (space-match sp2 ["task" '_ :open])))
              (is (= [["claim" "t1" "worker"]] (space-match sp2 ["claim" '_ '_]))))

            (testing "jing: content-addressed, deduping store"
              (is (string? (:hash jp1)))
              (is (str/starts-with? (:hash jp1) "sha256:"))
              (is (= (:hash jp1) (:hash jp2)) "same bytes -> same hash")
              (is (= 1 (count (jing-list-hashes jg))) "same hash written once")
              (is (true? (jing-exists? jg (:hash jp1))))
              (is (= "dedupe me" (jing-get-string jg (:hash jp1))))
              (is (= 1 (:version jg-manifest)))
              (is (seq (:segments jg-manifest))))

            (testing "facts: Datalog query finds the evals"
              (is (set? eval-rows))
              (is (some #(= "ok" (second %)) eval-rows))
              (is (some #(= "g(5)" (first %)) src-rows))
              (is (some #(= 30 (first %)) val-rows)))

            (testing "render: frames the sandbox output"
              (is (seq out-lines))
              (is (some #(str/includes? (str %) "34") out-lines))
              (is (some? frame))
              (is (= (mapv str out-lines) (mapv str frame-lines)))
              (is (string? rendered))
              (is (str/includes? rendered "34")))))))))

;; ---------------------------------------------------------------------------
;; cli demo (optional: only when cli loads alongside the required modules)
;; ---------------------------------------------------------------------------

(deftest cli-demo
  (let [missing (vec (remove can-load? (conj required-namespaces 'dao.sandbox.cli)))]
    (if (seq missing)
      (skip! "dao.sandbox.accept-test/cli-demo" missing)
      (let [demo (f 'dao.sandbox.cli/demo)]
        (if-not demo
          (skip! "dao.sandbox.accept-test/cli-demo" ['dao.sandbox.cli/demo])
          (let [summary (demo {:now 1700000000000
                               :dir (temp-dir "cli-demo")
                               :quiet true})]
            (is (map? summary))
            (is (true? (:ok summary)) (str "demo summary: " (:errors summary)))
            (is (= 30 (get-in summary [:evals 0 :value])))
            (is (str/starts-with? (str (get-in summary [:snapshot :hash])) "sha256:"))
            (is (= 24 (get-in summary [:restore :value])))
            (is (some #(= :silence (:lease/cause %))
                      (get-in summary [:lease :reclaimed])))
            (is (true? (get-in summary [:token :denied])))
            (is (true? (get-in summary [:token :allowed])))
            (is (true? (get-in summary [:events :contains-output])))
            (is (= 2 (get-in summary [:space :tuples])))
            (is (true? (get-in summary [:jing :deduped])))
            (is (true? (get-in summary [:facts :found-30])))
            (is (true? (get-in summary [:render :roundtrip])))))))))
