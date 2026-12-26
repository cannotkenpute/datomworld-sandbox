(ns dao.sandbox.space-test
  (:require [clojure.test :refer [deftest is testing]]
            [dao.sandbox.space :as space]))

(deftest create-is-empty-plain-data
  (let [s (space/create)]
    (is (= [] (space/all s)))
    (is (= [] (space/read s "alice")))
    (is (= [] (space/match s ['_])) "wildcard matches a 1-tuple; none exist")
    (is (= [] (space/match s [])))
    (is (map? s))
    (is (= :dao.space (:space/type s)))))

(deftest write!-appends-to-writers-log-and-returns-new-space
  (let [s0 (space/create)
        s1 (space/write! s0 "alice" ["task" "eval" "1 + 2"])]
    (is (= [] (space/all s0)) "original space is untouched (pure)")
    (is (= [["task" "eval" "1 + 2"]] (space/all s1)))
    (is (= [["task" "eval" "1 + 2"]] (space/read s1 "alice")))
    (is (= [] (space/read s1 "bob")) "no recipient named; others have empty logs")))

(deftest write!-coerces-sequential-tuples-to-vectors
  (let [s (space/write! (space/create) :w '(1 2))]
    (is (= [[1 2]] (space/all s)))
    (is (vector? (first (space/all s))))))

(deftest write!-accepts-any-width-including-zero
  (let [s (-> (space/create)
              (space/write! "a" [])
              (space/write! "a" [:only])
              (space/write! "a" [1 2 3 4 5]))]
    (is (= [[] [:only] [1 2 3 4 5]] (space/read s "a")))
    (is (= [[]] (space/match s [])))
    (is (= [[:only]] (space/match s ['_])))
    (is (= [[:only]] (space/match s ['_])))
    (is (= [[1 2 3 4 5]] (space/match s ['_ '_ '_ '_ '_])))))

(deftest write!-rejects-non-tuple-values
  (is (thrown? IllegalArgumentException
               (space/write! (space/create) "a" "not-a-tuple")))
  (is (thrown? IllegalArgumentException
               (space/write! (space/create) "a" {:x 1}))))

(deftest per-writer-logs-are-separate
  (let [s (-> (space/create)
              (space/write! "alice" [:task "build"])
              (space/write! "bob" [:task "test"])
              (space/write! "alice" [:claim "build"])
              (space/write! "carol" [:note "hello"])
              (space/write! "alice" [:task "ship"]))]
    (is (= [[:task "build"] [:claim "build"] [:task "ship"]]
           (space/read s "alice")))
    (is (= [[:task "test"]] (space/read s "bob")))
    (is (= [[:note "hello"]] (space/read s "carol")))
    (is (= [] (space/read s "dave")) "unknown writer has an empty log")
    (testing "all is global write order across writers"
      (is (= [[:task "build"] [:task "test"] [:claim "build"]
              [:note "hello"] [:task "ship"]]
             (space/all s))))))

(deftest match-exact-without-wildcards
  (let [s (-> (space/create)
              (space/write! "a" [:task "build" 1])
              (space/write! "b" [:task "test" 2]))]
    (is (= [[:task "build" 1]] (space/match s [:task "build" 1])))
    (is (= [] (space/match s [:task "build" 2])))
    (is (= [] (space/match s ["_" "build" 1]))
        "only the symbol `_` is a wildcard; the string \"_\" is a literal")
    (is (= [] (space/match s [:_ "build" 1]))
        "the keyword :_ is a literal, not a wildcard")))

(deftest match-wildcard-in-any-position
  (let [s (-> (space/create)
              (space/write! "a" [:task "build" 1])
              (space/write! "b" [:task "test" 2])
              (space/write! "c" [:claim "build" 3])
              (space/write! "d" [:note "other"]))]
    (is (= [[:task "build" 1] [:claim "build" 3]]
           (space/match s ['_ "build" '_]))
        "wildcards on both sides of a literal")
    (is (= [[:task "build" 1] [:task "test" 2]]
           (space/match s [:task '_ '_]))
        "wildcard matches string and number alike")
    (is (= [[:task "test" 2]]
           (space/match s ['_ '_ 2]))
        "value match in the last position, across widths")
    (let [s2 (space/write! s "e" ['emit "v"])]
      (is (= [['emit "v"]] (space/match s2 ['emit '_]))
          "non-wildcard symbols still match literally")
      (is (= [] (space/match s2 [:emit '_]))
          "symbol and keyword are distinct values"))))

(deftest match-requires-equal-width
  (let [s (-> (space/create)
              (space/write! "a" [:x 1])
              (space/write! "b" [:x 1 2]))]
    (is (= [[:x 1]] (space/match s ['_ '_])))
    (is (= [[:x 1 2]] (space/match s ['_ '_ '_])))
    (is (= [] (space/match s ['_])) "narrower template matches nothing")
    (is (= [] (space/match s ['_ '_ '_ '_])) "wider template matches nothing")))

(deftest match-is-cross-writer-and-in-write-order
  (let [s (-> (space/create)
              (space/write! "alice" [:task "build"])
              (space/write! "bob" [:task "test"])
              (space/write! "alice" [:claim "build"])
              (space/write! "bob" [:claim "test"])
              (space/write! "carol" [:task "doc"]))]
    (is (= [[:task "build"] [:task "test"] [:task "doc"]]
           (space/match s [:task '_]))
        "tuples from every writer, in global write order")
    (is (= [[:claim "build"] [:claim "test"]]
           (space/match s [:claim '_]))
        "including claim tuples written by different writers")))

(deftest no-take-semantics
  (let [s (-> (space/create)
              (space/write! "alice" [:task "build"]))
        matched (space/match s [:task '_])
        claimed (space/write! s "bob" [:claim "build"])]
    (testing "reading and matching never remove a tuple"
      (is (= [[:task "build"]] matched))
      (is (= [[:task "build"]] (space/match claimed [:task '_])))
      (is (= [[:task "build"]] (space/match claimed [:task '_]))
          "matching twice returns the same result")
      (is (= [[:task "build"]] (space/read claimed "alice"))))
    (testing "a claim is another write, not a removal"
      (is (= [[:claim "build"]] (space/read claimed "bob")))
      (is (= [[:task "build"] [:claim "build"]] (space/all claimed)))
      (is (= [[:claim "build"]] (space/match claimed [:claim '_]))))
    (testing "multiple claims accumulate alongside the original post"
      (let [s2 (-> claimed
                   (space/write! "bob" [:claim "build"])
                   (space/write! "carol" [:claim "build"]))]
        (is (= [[:task "build"] [:claim "build"] [:claim "build"]
                [:claim "build"]]
               (space/match s2 ['_ "build"])))
        (is (= 3 (count (space/match s2 [:claim '_]))))
        (is (= [[:task "build"] [:claim "build"] [:claim "build"]
                [:claim "build"]]
               (space/all s2)))))))

(deftest write!-handles-arbitrary-values-and-nil-writer
  (let [s (-> (space/create)
              (space/write! nil [:from :nil-key])
              (space/write! "a" [1 {:nested [1 2]} "s"])
              (space/write! "a" [\c true 3.5]))]
    (is (= [[:from :nil-key]] (space/read s nil)))
    (is (= [[:from :nil-key]] (space/match s [:from '_])))
    (is (= [[1 {:nested [1 2]} "s"]] (space/match s ['_ {:nested [1 2]} '_])))
    (is (= [[\c true 3.5]] (space/match s ['_ true '_])))))

(deftest match-does-not-treat-wildcard-inside-nested-values
  (let [s (space/write! (space/create) "a" [:x ['_ 1]])]
    (is (= [[:x ['_ 1]]] (space/match s [:x ['_ 1]]))
        "nested `_` is compared as data, not interpreted")
    (is (= [] (space/match s [:x ['_ 2]])))))

(deftest space-rejects-bad-input
  (is (thrown? IllegalArgumentException (space/read {} "a")))
  (is (thrown? IllegalArgumentException (space/all [:not :a :space])))
  (is (thrown? IllegalArgumentException (space/write! "nope" "a" [1])))
  (is (thrown? IllegalArgumentException (space/match (space/create) "not-a-template"))))
