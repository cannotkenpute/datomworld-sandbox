(ns dao.sandbox.web-test
  "Tests for dao.sandbox.web (backend D): http-kit JSON API + static serving.

   Everything runs against a real server on an ephemeral 127.0.0.1 port with a
   real java.net.http client. Session routes need `dao.sandbox.service` (§2C),
   which another agent writes concurrently; those tests are guarded by
   `web/service-available?` and print a SKIP note when it is absent so static
   serving, health and the error envelopes are still exercised."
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
    (java.nio.file.attribute FileAttribute)))


;; =============================================================================
;; HTTP client helpers
;; =============================================================================

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- request
  "Send one request to `base` + `path`. `:body` may be a string or map (JSON).
   Returns {:status :headers (lower-case keys) :body :json}."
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


;; =============================================================================
;; Server fixture
;; =============================================================================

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
;; Temp static tree (for :public-dir tests + traversal)
;; =============================================================================

(defn- temp-public-tree
  "A throwaway static root: <tmp>/public/{index.html, css/app.css, js/x.js,
   sub/page.html, sub/my page.html} plus <tmp>/secret.txt *outside* the root
   (the traversal target)."
  []
  (let [root (.toFile (Files/createTempDirectory "sbx-web-test"
                                                 (into-array FileAttribute [])))
        pub (io/file root "public")]
    (doseq [d [pub (io/file pub "css") (io/file pub "js") (io/file pub "sub")]]
      (.mkdirs d))
    (spit (io/file pub "index.html") "<!DOCTYPE html><html><body>root-index</body></html>")
    (spit (io/file pub "css" "app.css") "body{color:red}")
    (spit (io/file pub "js" "x.js") "console.log(1)")
    (spit (io/file pub "sub" "page.html") "<h1>sub page</h1>")
    (spit (io/file pub "sub" "my page.html") "<h1>spaced</h1>")
    (spit (io/file root "secret.txt") "TOP SECRET")
    pub))


;; =============================================================================
;; Lifecycle
;; =============================================================================

(deftest start-and-stop-test
  (testing "start! returns the documented handle and stop! frees the port"
    (let [srv (start-test-server)]
      (is (map? srv))
      (is (pos? (long (:port srv))))
      (is (instance? clojure.lang.IAtom (:state srv)))
      (is (some? (:server srv)))
      (is (fn? (:stop-fn srv)))
      (is (or (nil? (:sweeper srv)) (fn? (:sweeper srv))))
      (is (= {:sessions {} :seq 0} @(:state srv)))
      (is (= :stopped (web/stop! srv)))
      (is (= :stopped (web/stop! srv)))          ; idempotent
      (let [port (:port srv)]
        (let [srv2 (web/start! {:port port :ip "127.0.0.1" :sweeper-ms nil})]
          (try
            (is (= port (:port srv2)))
            (is (= 200 (:status (request (base-url srv2) {:path "/api/health"}))))
            (finally (web/stop! srv2))))))))

(deftest state-option-test
  (testing "an explicit state atom is shared, not replaced"
    (let [state (atom {:sessions {} :seq 0})
          srv (start-test-server {:state state})]
      (try
        (is (identical? state (:state srv)))
        (finally (web/stop! srv)))))

  (testing "a state map is wrapped in an atom"
    (let [srv (start-test-server {:state {:sessions {"s0" {:id "s0"}} :seq 1}})]
      (try
        (is (instance? clojure.lang.IAtom (:state srv)))
        (is (contains? (:sessions @(:state srv)) "s0"))
        (finally (web/stop! srv))))))


;; =============================================================================
;; Health + static from the real classpath (resources/public)
;; =============================================================================

(deftest health-test
  (with-server [srv {}]
    (let [base (base-url srv)
          r (request base {:path "/api/health"})]
      (is (= 200 (:status r)))
      (is (= "application/json; charset=utf-8" (get-in r [:headers "content-type"])))
      (is (= "ok" (:status (:json r))))
      (is (true? (:ok (:json r))))
      (is (= "dao-sandbox" (:service (:json r))))
      (is (number? (:time (:json r))))
      (is (<= 0 (- (System/currentTimeMillis) (long (:time (:json r)))) 5000)))))

(deftest static-classpath-test
  (with-server [srv {}]
    (let [base (base-url srv)]
      (if (io/resource "public/index.html")
        (testing "GET / serves public/index.html"
          (let [r (request base {:path "/"})]
            (is (= 200 (:status r)))
            (is (= "text/html; charset=utf-8" (get-in r [:headers "content-type"])))
            (is (re-find #"(?i)<html" (:body r)))))
        (println "SKIP static-classpath index: resources/public/index.html not on classpath"))

      (if (io/resource "public/css/app.css")
        (testing "GET /css/app.css: css content type + no-store"
          (let [r (request base {:path "/css/app.css"})]
            (is (= 200 (:status r)))
            (is (= "text/css; charset=utf-8" (get-in r [:headers "content-type"])))
            (is (= "no-store" (get-in r [:headers "cache-control"])))
            (is (pos? (count (:body r))))))
        (println "SKIP static-classpath css: resources/public/css/app.css not on classpath"))

      (if (io/resource "public/js/store.js")
        (testing "GET /js/store.js: js content type + no-store"
          (let [r (request base {:path "/js/store.js"})]
            (is (= 200 (:status r)))
            (is (= "application/javascript; charset=utf-8"
                   (get-in r [:headers "content-type"])))
            (is (= "no-store" (get-in r [:headers "cache-control"])))))
        (println "SKIP static-classpath js: resources/public/js/store.js not on classpath"))

      (testing "missing static -> 404 JSON"
        (let [r (request base {:path "/definitely-not-here.js"})]
          (is (= 404 (:status r)))
          (is (= "application/json; charset=utf-8" (get-in r [:headers "content-type"])))
          (is (= "error" (:status (:json r))))
          (is (= "not_found" (:code (:json r)))))))))


;; =============================================================================
;; Static from a temp directory: index, mime, cache, traversal, 405
;; =============================================================================

(deftest static-public-dir-test
  (let [pub (temp-public-tree)]
    (with-server [srv {:public-dir pub}]
      (let [base (base-url srv)]
        (testing "/ and index.html"
          (let [r (request base {:path "/"})]
            (is (= 200 (:status r)))
            (is (= "text/html; charset=utf-8" (get-in r [:headers "content-type"])))
            (is (str/includes? (:body r) "root-index")))
          (let [r (request base {:path "/index.html"})]
            (is (= 200 (:status r)))
            (is (str/includes? (:body r) "root-index"))))

        (testing "css and js by path, with no-store"
          (let [r (request base {:path "/css/app.css"})]
            (is (= 200 (:status r)))
            (is (= "text/css; charset=utf-8" (get-in r [:headers "content-type"])))
            (is (= "no-store" (get-in r [:headers "cache-control"])))
            (is (= "body{color:red}" (:body r))))
          (let [r (request base {:path "/js/x.js"})]
            (is (= 200 (:status r)))
            (is (= "application/javascript; charset=utf-8"
                   (get-in r [:headers "content-type"])))
            (is (= "no-store" (get-in r [:headers "cache-control"])))))

        (testing "nested file and percent-encoded name"
          (is (= 200 (:status (request base {:path "/sub/page.html"}))))
          (let [r (request base {:path "/sub/my%20page.html"})]
            (is (= 200 (:status r)))
            (is (str/includes? (:body r) "spaced"))))

        (testing "missing static -> 404 JSON not_found"
          (let [r (request base {:path "/nope.js"})]
            (is (= 404 (:status r)))
            (is (= "error" (:status (:json r))))
            (is (= "not_found" (:code (:json r))))))

        (testing "path traversal is rejected (never 200, never leaks the secret)"
          (doseq [p ["/../secret.txt"
                     "/%2e%2e/secret.txt"
                     "/%2E%2E/secret.txt"
                     "/css/../../secret.txt"
                     "/sub/../../secret.txt"
                     "/..%2fsecret.txt"
                     "/%2e%2e%2fsecret.txt"
                     "/....//secret.txt"
                     "/%2e%2e%5csecret.txt"]]
            (let [r (request base {:path p})]
              (is (not= 200 (:status r)) (str "traversal must not succeed: " p))
              (is (not (str/includes? (:body r) "TOP SECRET"))
                  (str "traversal leaked secret: " p))
              (is (= 404 (:status r)) (str "expected 404 for " p)))))

        (testing "wrong method on static -> 405"
          (let [r (request base {:method :put :path "/index.html" :body "x"})]
            (is (= 405 (:status r)))
            (is (= "method_not_allowed" (:code (:json r))))))))))


;; =============================================================================
;; API error envelopes (work with or without the service ns)
;; =============================================================================

(deftest api-404-and-405-test
  (with-server [srv {}]
    (let [base (base-url srv)]
      (testing "unknown api route -> 404 error envelope"
        (doseq [p ["/api/nope" "/api" "/api/sessions/s1/bogus" "/api/sessions/s1/files"]]
          (let [r (request base {:path p})]
            (is (= 404 (:status r)) (str p))
            (is (= "application/json; charset=utf-8" (get-in r [:headers "content-type"])))
            (is (= "error" (:status (:json r))))
            (is (= "not_found" (:code (:json r)))))))

      (testing "wrong methods -> 405 method_not_allowed"
        (doseq [[m p] [[:post "/api/health"]
                       [:delete "/api/health"]
                       [:delete "/api/sessions"]
                       [:put "/api/sessions"]
                       [:put "/api/sessions/s1"]
                       [:get "/api/sessions/s1/eval"]
                       [:get "/api/sessions/s1/share"]]]
          (let [r (request base {:method m :path p})]
            (is (= 405 (:status r)) (str m " " p))
            (is (= "method_not_allowed" (:code (:json r))))))))))

(deftest invalid-json-test
  (with-server [srv {}]
    (let [base (base-url srv)]
      (testing "malformed JSON body -> 400 bad_request"
        (let [r (request base {:method :post :path "/api/sessions" :body "{not json"})]
          (is (= 400 (:status r)))
          (is (= "error" (:status (:json r))))
          (is (= "bad_request" (:code (:json r)))))
        (let [r (request base {:method :put
                               :path "/api/sessions/s1/files/main.py"
                               :body "{\"source\": "})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))

      (testing "JSON that is not an object -> 400"
        (let [r (request base {:method :post :path "/api/sessions" :body "[1,2,3]"})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r)))))))))

(deftest file-body-validation-test
  (with-server [srv {}]
    (let [base (base-url srv)]
      (testing "PUT file without a source string -> 400"
        (let [r (request base {:method :put
                               :path "/api/sessions/s1/files/main.py"
                               :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))
      (testing "PUT file with a traversal path -> 400 invalid path"
        (let [r (request base {:method :put
                               :path "/api/sessions/s1/files/..%2f..%2fetc%2fpasswd"
                               :body {:source "x = 1"}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))
      (testing "POST eval without code -> 400"
        (let [r (request base {:method :post :path "/api/sessions/s1/eval" :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))
      (testing "POST run without path -> 400"
        (let [r (request base {:method :post :path "/api/sessions/s1/run" :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))
      (testing "POST share without caps -> 400"
        (let [r (request base {:method :post :path "/api/sessions/s1/share" :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r)))))))))


;; =============================================================================
;; Sessions list without the service, auth denial shape
;; =============================================================================

(deftest sessions-list-test
  (with-server [srv {}]
    (let [r (request (base-url srv) {:path "/api/sessions"})]
      (if (web/service-available?)
        (do
          (is (= 200 (:status r)))
          (is (= "ok" (:status (:json r))))
          (is (sequential? (:sessions (:json r)))))
        (do
          (println "SKIP sessions-list-test (contents): dao.sandbox.service not on classpath")
          (testing "no service -> 503 unavailable"
            (is (= 503 (:status r)))
            (is (= "error" (:status (:json r))))
            (is (= "unavailable" (:code (:json r))))))))))

(deftest auth-denial-test
  (with-server [srv {}]
    (let [base (base-url srv)
          check-denied (fn [r what]
                         (is (= 403 (:status r)) what)
                         (is (= "application/json; charset=utf-8"
                                (get-in r [:headers "content-type"])) what)
                         (is (= "error" (:status (:json r))) what)
                         (is (= "capability denied" (:error (:json r))) what)
                         (is (= "denied" (:code (:json r))) what))]
      (if (web/service-available?)
        (let [cr (request base {:method :post :path "/api/sessions" :body {:name "Auth Box"}})
              id (:id (:json cr))]
          (is (= 200 (:status cr)))
          (is (string? id))
          (let [sess-path (str "/api/sessions/" id)]
            (testing "no token -> 403 {\"status\":\"error\",\"error\":\"capability denied\",\"code\":\"denied\"}"
              (check-denied (request base {:path sess-path}) "no token GET session")
              (check-denied (request base {:method :delete :path sess-path}) "no token DELETE session")
              (check-denied (request base {:method :post :path (str sess-path "/eval")
                                           :body {:code "1 + 1"}}) "no token eval"))
            (testing "bad token -> 403 with the same shape"
              (check-denied (request base {:path sess-path :token "not-a-real-token"})
                            "bad token GET session")
              (check-denied (request base {:method :post :path (str sess-path "/eval")
                                           :token "garbage" :body {:code "1 + 1"}})
                            "bad token eval"))
            (testing "token from another session -> 403 denied"
              (let [cr2 (request base {:method :post :path "/api/sessions" :body {:name "Other"}})
                    other-token (:token (:json cr2))]
                (check-denied (request base {:path sess-path :token other-token})
                              "foreign token GET session")))
            (testing "unknown session with a real token -> 404 not_found"
              (let [r (request base {:path "/api/sessions/nope-nope"
                                     :token (:token (:json cr))})]
                (is (= 404 (:status r)))
                (is (= "not_found" (:code (:json r))))))))
        (do
          (println "SKIP auth-denial-test (403 shape): dao.sandbox.service not on classpath")
          (testing "service unavailable -> 503 unavailable"
            (let [r (request base {:path "/api/sessions/s1"})]
              (is (= 503 (:status r)))
              (is (= "unavailable" (:code (:json r)))))))))))


;; =============================================================================
;; Full session flow (only when dao.sandbox.service is present)
;; =============================================================================

(deftest session-flow-test
  (if-not (web/service-available?)
    (println "SKIP session-flow-test: dao.sandbox.service not on classpath")
    (with-server [srv {}]
      (let [base (base-url srv)]
        (testing "POST /api/sessions creates a session with an owner token"
          (let [r (request base {:method :post :path "/api/sessions" :body {:name "Test Box"}})
                j (:json r)]
            (is (= 200 (:status r)))
            (is (= "ok" (:status j)))
            (is (string? (:id j)))
            (is (= "Test Box" (:name j)))
            (is (and (string? (:token j)) (pos? (count (:token j)))))
            (let [id (:id j)
                  token (:token j)]
              (testing "GET /api/sessions lists it"
                (let [lr (request base {:path "/api/sessions"})
                      ids (set (map :id (:sessions (:json lr))))]
                  (is (= 200 (:status lr)))
                  (is (contains? ids id))))

              (testing "GET /api/sessions/:id with Bearer returns session + sources"
                (let [gr (request base {:path (str "/api/sessions/" id) :token token})
                      j (:json gr)
                      sess (:session j)]
                  (is (= 200 (:status gr)))
                  (is (= "ok" (:status j)))
                  (is (= id (:id sess)))
                  (is (vector? (:files sess)))
                  (is (vector? (:functions sess)))
                  (is (map? (:lease sess)))
                  (is (map? (:sandbox sess)))
                  (is (map? (:sources j)))))

              (testing "?token= is accepted too"
                (let [gr (request base {:path (str "/api/sessions/" id "?token=" token)})]
                  (is (= 200 (:status gr)))))

              (testing "wrong token -> 403 denied"
                (let [gr (request base {:path (str "/api/sessions/" id) :token "nope"})]
                  (is (= 403 (:status gr)))
                  (is (= "denied" (:code (:json gr))))))

              (testing "PUT + GET file round-trip"
                (let [src "x = 2\nprint(x * 3)\nx + 1\n"
                      pr (request base {:method :put
                                        :path (str "/api/sessions/" id "/files/main.py")
                                        :token token
                                        :body {:source src}})
                      gr (request base {:path (str "/api/sessions/" id "/files/main.py")
                                        :token token})]
                  (is (= 200 (:status pr)))
                  (is (= "ok" (:status (:json pr))))
                  (is (= "main.py" (:path (:json pr))))
                  (is (= 200 (:status gr)))
                  (is (= "main.py" (:path (:json gr))))
                  (is (= src (:source (:json gr))))))

              (testing "GET missing file -> 404 not_found"
                (let [gr (request base {:path (str "/api/sessions/" id "/files/nope.py")
                                        :token token})]
                  (is (= 404 (:status gr)))
                  (is (= "not_found" (:code (:json gr))))))

              (testing "POST eval returns the 2.5 eval shape"
                (let [er (request base {:method :post
                                        :path (str "/api/sessions/" id "/eval")
                                        :token token
                                        :body {:code "1 + 1"}})
                      j (:json er)]
                  (is (= 200 (:status er)))
                  (is (contains? #{"ok" "error"} (:status j)))
                  (is (contains? j :value))
                  (is (contains? j :valueText))
                  (is (vector? (:output j)))
                  (is (contains? j :error))
                  (is (number? (:ms j)))
                  (when (= "error" (:status j))
                    (println "NOTE session-flow eval reported error:" (:error j)))))

              (testing "POST eval with bad code is a 200 with status error"
                (let [er (request base {:method :post
                                        :path (str "/api/sessions/" id "/eval")
                                        :token token
                                        :body {:code "for i in range(3)\n  pass"}})
                      j (:json er)]
                  (is (= 200 (:status er)))
                  (is (= "error" (:status j)))
                  (is (some? (:error j)))))

              (testing "snapshot -> snapshots -> restore"
                (let [sr (request base {:method :post
                                        :path (str "/api/sessions/" id "/snapshot")
                                        :token token})
                      hash (:hash (:json sr))]
                  (is (= 200 (:status sr)))
                  (is (= "ok" (:status (:json sr))))
                  (is (string? hash))
                  (let [lr (request base {:path (str "/api/sessions/" id "/snapshots")
                                          :token token})]
                    (is (= 200 (:status lr)))
                    (is (vector? (:snapshots (:json lr))))
                    (is (some #(= hash (:hash %)) (:snapshots (:json lr)))))
                  (let [rr (request base {:method :post
                                          :path (str "/api/sessions/" id "/restore")
                                          :token token
                                          :body {:hash hash}})]
                    (is (= 200 (:status rr)))
                    (is (true? (:restored (:json rr))))
                    (is (= hash (:hash (:json rr)))))))

              (testing "lease + renew + output + functions"
                (let [lr (request base {:path (str "/api/sessions/" id "/lease") :token token})]
                  (is (= 200 (:status lr)))
                  (is (contains? (:json lr) :state))
                  (is (number? (:remainingMs (:json lr)))))
                (let [rr (request base {:method :post
                                        :path (str "/api/sessions/" id "/renew")
                                        :token token})]
                  (is (= 200 (:status rr)))
                  (is (map? (:lease (:json rr)))))
                (let [orr (request base {:path (str "/api/sessions/" id "/output") :token token})]
                  (is (= 200 (:status orr)))
                  (is (vector? (:output (:json orr)))))
                (let [fr (request base {:path (str "/api/sessions/" id "/functions") :token token})]
                  (is (= 200 (:status fr)))
                  (is (vector? (:functions (:json fr))))))

              (testing "share read-only token: read works, eval is 403"
                (let [shr (request base {:method :post
                                         :path (str "/api/sessions/" id "/share")
                                         :token token
                                         :body {:caps ["sandbox/read"] :ttlSeconds 3600}})
                      scoped (:token (:json shr))]
                  (is (= 200 (:status shr)))
                  (is (string? scoped))
                  (is (= ["sandbox/read"] (vec (map str (:caps (:json shr))))))
                  (let [gr (request base {:path (str "/api/sessions/" id) :token scoped})]
                    (is (= 200 (:status gr))))
                  (let [er (request base {:method :post
                                          :path (str "/api/sessions/" id "/eval")
                                          :token scoped
                                          :body {:code "1 + 1"}})]
                    (is (= 403 (:status er)))
                    (is (= "capability denied" (:error (:json er))))
                    (is (= "denied" (:code (:json er)))))))

              (testing "unknown session -> 404 not_found envelope"
                (let [gr (request base {:path "/api/sessions/does-not-exist" :token token})]
                  (is (= 404 (:status gr)))
                  (is (= "error" (:status (:json gr))))
                  (is (= "no such session" (:error (:json gr))))
                  (is (= "not_found" (:code (:json gr))))))

              (testing "DELETE /api/sessions/:id -> closed:true"
                (let [dr (request base {:method :delete
                                        :path (str "/api/sessions/" id)
                                        :token token})]
                  (is (= 200 (:status dr)))
                  (is (= "ok" (:status (:json dr))))
                  (is (true? (:closed (:json dr)))))))))))))


;; =============================================================================
;; Terminal routes (§2D): POST /api/sessions/:id/terminal + …/install
;; =============================================================================

(deftest terminal-routes
  (with-server [srv {}]
    (let [base (base-url srv)
          create (request base {:method :post :path "/api/sessions" :body {:name "Term Box"}})
          sid (:id (:json create))
          token (:token (:json create))
          term-path (str "/api/sessions/" sid "/terminal")
          install-path (str "/api/sessions/" sid "/install")]
      (testing "400 on a missing or blank command"
        (let [r (request base {:method :post :path term-path :token token :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))
          (is (= "command is required" (:error (:json r)))))
        (let [r (request base {:method :post :path term-path :token token :body {:command "  "}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))
          (is (= "command is required" (:error (:json r)))))
        (let [r (request base {:method :post :path term-path :token token :body {:command 42}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))

      (testing "400 on a missing or empty packages list"
        (let [r (request base {:method :post :path install-path :token token :body {}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))
          (is (= "packages is required" (:error (:json r)))))
        (let [r (request base {:method :post :path install-path :token token :body {:packages []}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))
          (is (= "packages is required" (:error (:json r)))))
        (let [r (request base {:method :post :path install-path :token token :body {:packages "colorama"}})]
          (is (= 400 (:status r)))
          (is (= "bad_request" (:code (:json r))))))

      (testing "403 without a token (both routes)"
        (doseq [[m p b] [[:post term-path {:command "ls"}]
                         [:post install-path {:packages ["colorama==0.4.6"]}]]]
          (let [r (request base {:method m :path p :body b})]
            (is (= 403 (:status r)) (str m " " p))
            (is (= "error" (:status (:json r))))
            (is (= "capability denied" (:error (:json r))))
            (is (= "denied" (:code (:json r)))))))

      (testing "403 with a bad token (both routes)"
        (doseq [[m p b] [[:post term-path {:command "ls"}]
                         [:post install-path {:packages ["colorama==0.4.6"]}]]]
          (let [r (request base {:method m :path p :token "not-a-token" :body b})]
            (is (= 403 (:status r)) (str m " " p))
            (is (= "denied" (:code (:json r)))))))

      (testing "wrong method -> 405"
        (doseq [p [term-path install-path]]
          (let [r (request base {:method :get :path p :token token})]
            (is (= 405 (:status r)) (str "GET " p))
            (is (= "method_not_allowed" (:code (:json r)))))))

      (testing "a session that never ran reports the sandbox error (in-band 200)"
        (when (web/service-available?)
          (let [r (request base {:method :post :path term-path :token token
                                 :body {:command "ls /work"}})
                j (:json r)]
            (is (= 200 (:status r)))
            (is (= "error" (:status j)))
            (is (= "run a Python file first to start the sandbox" (:error j)))
            (is (= "/work" (:cwd j))))
          (let [r (request base {:method :post :path install-path :token token
                                 :body {:packages ["colorama==0.4.6"]}})]
            ;; the service has no per-package error shape, so a non-auth
            ;; failure surfaces through the shared §2.5 error envelope (400)
            (is (= 400 (:status r)))
            (is (= "error" (:status (:json r))))
            (is (= "run a Python file first to start the sandbox" (:error (:json r)))))))

      (testing "unknown session -> 404 not_found"
        (when (web/service-available?)
          (let [r (request base {:method :post
                                 :path "/api/sessions/nope-nope/terminal"
                                 :token token
                                 :body {:command "ls"}})]
            (is (= 404 (:status r)))
            (is (= "not_found" (:code (:json r))))))))))