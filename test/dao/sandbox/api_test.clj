(ns dao.sandbox.api-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [dao.stream :as ds]
    [dao.stream.apply :as apply]
    [dao.sandbox.api :as api]))


(defn- drain
  "Read all values on a stream from cursor 0 with a dao.stream.apply reader."
  [reader stream]
  (loop [cursor {:position 0} acc []]
    (let [r (reader stream cursor)]
      (if (map? r)
        (recur (:cursor r) (conj acc (:ok r)))
        acc))))


(defn- add-handler
  "Handler over a map state {:served n}: counts its calls and answers :op/add
   with the sum of its args, :op/echo with its args, :op/tag with op+args."
  [state op args]
  (let [state' (update state :served (fnil inc 0))]
    (case op
      :op/add [state' (apply + args)]
      :op/echo [state' args]
      :op/tag [state' {:op op :args args}])))


(deftest make-pair-test
  (testing "make-pair returns two distinct open ringbuffer streams"
    (let [pair (api/make-pair)]
      (is (= #{:request :response} (set (keys pair))))
      (is (not (identical? (:request pair) (:response pair))))
      (is (not (ds/closed? (:request pair))))
      (is (not (ds/closed? (:response pair)))))
    (testing "a fresh pair has nothing pending and yields no responses"
      (let [pair (api/make-pair)]
        (is (= [] (drain apply/next-request (:request pair))))
        (is (= [] (drain apply/next-response (:response pair))))))))


(deftest send-and-serve-single-op-test
  (testing "send an op, serve it, read the response"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/add [10 20])
          state0 {:served 0}
          state1 (api/serve-once! pair add-handler state0)]
      (is (keyword? id))
      (is (= {:served 0} state0) "state is plain data, not mutated")
      (is (= {:served 1} state1))
      (testing "the request on the wire uses dao.stream.apply shape"
        (let [req (first (drain apply/next-request (:request pair)))]
          (is (apply/request? req))
          (is (= id (apply/request-id req)))
          (is (= :op/add (apply/request-op req)))
          (is (= [10 20] (apply/request-args req)))))
      (testing "the response on the wire uses dao.stream.apply shape"
        (let [resp (first (drain apply/next-response (:response pair)))]
          (is (apply/response? resp))
          (is (= id (apply/response-id resp)))
          (is (= 30 (apply/response-value resp)))))
      (is (= 30 (api/await-response pair id))))))


(deftest sequential-ops-test
  (testing "multiple sequential ops thread state and match ids"
    (let [pair (api/make-pair)
          id1 (api/send-request! pair :op/add [1 2])
          s1 (api/serve-once! pair add-handler {:served 0})
          id2 (api/send-request! pair :op/add [10 20])
          s2 (api/serve-once! pair add-handler s1)
          id3 (api/send-request! pair :op/echo ["hi"])
          s3 (api/serve-once! pair add-handler s2)
          reqs (drain apply/next-request (:request pair))
          resps (drain apply/next-response (:response pair))]
      (is (= {:served 1} s1))
      (is (= {:served 2} s2))
      (is (= {:served 3} s3))
      (is (distinct? id1 id2 id3))
      (is (= 3 (count reqs)))
      (is (= 3 (count resps)))
      (is (every? apply/request? reqs))
      (is (every? apply/response? resps))
      (is (= [id1 id2 id3] (mapv apply/request-id reqs)))
      (is (= [id1 id2 id3] (mapv apply/response-id resps)))
      (is (= 3 (api/await-response pair id1)))
      (is (= 30 (api/await-response pair id2)))
      (is (= ["hi"] (api/await-response pair id3)))
      (testing "out-of-order await still resolves by id"
        (is (= 30 (api/await-response pair id2)))
        (is (= 3 (api/await-response pair id1)))))))


(deftest args-shape-test
  (testing "vector args reach the handler verbatim"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/tag [1 2 3])
          _ (api/serve-once! pair add-handler {:served 0})]
      (is (= {:op :op/tag :args [1 2 3]} (api/await-response pair id)))))
  (testing "map args reach the handler as the same map"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/tag {:path "main.py" :n 2})
          _ (api/serve-once! pair add-handler {:served 0})]
      (is (= {:op :op/tag :args {:path "main.py" :n 2}} (api/await-response pair id)))))
  (testing "nil result values still produce a valid response"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/echo [])
          _ (api/serve-once! pair (fn [s _op _args] [s nil]) nil)]
      (is (nil? (api/await-response pair id)))
      (is (= 1 (count (drain apply/next-response (:response pair))))))))


(deftest nothing-pending-test
  (testing "serving an empty pair returns state unchanged and writes nothing"
    (let [pair (api/make-pair)]
      (is (= :same (api/serve-once! pair add-handler :same)))
      (is (= [] (drain apply/next-response (:response pair))))))
  (testing "serving after everything is answered does not duplicate responses"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/add [2 3])
          s1 (api/serve-once! pair add-handler {:served 0})
          s2 (api/serve-once! pair add-handler s1)]
      (is (= {:served 1} s1))
      (is (= {:served 1} s2))
      (is (= 1 (count (drain apply/next-response (:response pair)))))
      (is (= 5 (api/await-response pair id))))))


(deftest error-cases-test
  (testing "await-response throws for an unknown or unserved id"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/add [1 1])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"No dao.sandbox.api response for request id"
            (api/await-response pair id)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"No dao.sandbox.api response for request id"
            (api/await-response pair :sbx.api/never)))))
  (testing "send-request! rejects a non-keyword op"
    (let [pair (api/make-pair)]
      (is (thrown? Exception (api/send-request! pair "op/add" [1 2])))))
  (testing "a throwing handler appends nothing and leaves the request pending"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/add [4 5])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
            (api/serve-once! pair (fn [s _op _args]
                                    (throw (ex-info "boom" {:state s})))
                             :st)))
      (is (= [] (drain apply/next-response (:response pair))))
      (is (= {:served 1} (api/serve-once! pair add-handler {:served 0})))
      (is (= 9 (api/await-response pair id)))))
  (testing "a handler that does not return [state' result] is rejected"
    (let [pair (api/make-pair)
          id (api/send-request! pair :op/add [1 1])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"must return \[state' result\]"
            (api/serve-once! pair (fn [_ _ _] :not-a-pair) 0)))
      (is (= [] (drain apply/next-response (:response pair))))
      (is (= {:served 1} (api/serve-once! pair add-handler {:served 0})))
      (is (= 2 (api/await-response pair id))))))
