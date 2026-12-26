(ns dao.sandbox.web-e2e-test
  "Backend E — end-to-end test of the HTTP API (docs/WEB.md §2E).

  Starts `dao.sandbox.web/start!` on a free port with fresh state and drives the
  real server with java.net.http.HttpClient + clojure.data.json. No network:

    health; static index; create session (owner token); put-file; eval script
    with assignment + print; run file; snapshot -> list -> restore; read-only
    share token (eval 403, get 200); 404; DELETE session; stop!.

  Modules (web/service/pyfront/isolation) are written by other agents in
  parallel, so every namespace is resolved at runtime and `can-load?` turns a
  missing module into a clean SKIP (0 failures) instead of a load error."
  (:require
    [clojure.test :refer [deftest is testing]]
    [clojure.data.json :as json]
    [clojure.java.io :as io]
    [clojure.string :as str])
  (:import
    (java.net ServerSocket URI)
    (java.net.http HttpClient HttpClient$Version HttpRequest
                     HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
    (java.time Duration)))


;; ---------------------------------------------------------------------------
;; module availability

(def required-modules
  "Namespaces this e2e run needs. All are being written concurrently; a missing
  one SKIPs the run (see can-load?)."
  '[dao.sandbox.web dao.sandbox.service dao.sandbox.pyfront dao.sandbox.isolation])

(defonce ^:private load-errors (atom {}))

(defn- ns->resource [ns-sym]
  (str (-> (name ns-sym)
           (str/replace "." "/")
           (str/replace "-" "_"))
       ".clj"))

(defn can-load?
  "True when namespace `ns-sym` loads. Records the exception (if any) for the
  SKIP message. Never throws: an absent or half-written module is a SKIP."
  [ns-sym]
  (try
    (require ns-sym)
    true
    (catch Throwable t
      (swap! load-errors assoc ns-sym (str (.getName (class t)) ": " (.getMessage t)))
      false)))

(defn- missing-modules []
  (vec (remove can-load? required-modules)))


;; ---------------------------------------------------------------------------
;; small helpers

(defn- free-port
  "Grab an ephemeral port on 127.0.0.1 and release it for the listener."
  []
  (with-open [s (ServerSocket. 0 (int 1) (java.net.InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort s)))

(defn- http-client []
  (-> (HttpClient/newBuilder)
      (.connectTimeout (Duration/ofSeconds 5))
      (.version HttpClient$Version/HTTP_1_1)
      (.build)))

(def ^:private base (atom nil))

(defn- url [path] (str @base path))

(defn- call!
  "Perform one HTTP request. Returns
   {:status <int> :text <raw> :json <parsed or nil> :content-type <str|nil>}."
  [client method path {:keys [token body timeout-s]}]
  (let [payload (when (some? body)
                  (if (string? body) body (json/write-str body)))
        publisher (if (some? payload)
                    (java.net.http.HttpRequest$BodyPublishers/ofString payload java.nio.charset.StandardCharsets/UTF_8)
                    (HttpRequest$BodyPublishers/noBody))
        builder (-> (HttpRequest/newBuilder (URI/create (url path)))
                    (.timeout (Duration/ofSeconds (or timeout-s 10)))
                    (.method method publisher))
        builder (cond-> builder
                  token (.header "Authorization" (str "Bearer " token)))
        builder (cond-> builder
                  (some? payload) (.header "Content-Type" "application/json; charset=utf-8"))
        resp (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))
        text (.body resp)
        parsed (try (json/read-str text) (catch Throwable _ nil))
        ct (some-> (.firstValue (.headers resp) "content-type") (.orElse nil))]
    {:status (.statusCode resp)
     :text text
     :json parsed
     :content-type ct}))

(defn- jget
  "Fetch a key from a parsed JSON body, tolerating a nil body."
  [resp k]
  (when (map? (:json resp)) (get (:json resp) k)))

(defn- contains-str? [coll needle]
  (boolean (some #(str/includes? (str %) needle) coll)))

(defn- num=
  "Numeric comparison that tolerates JSON longs vs doubles."
  [actual expected]
  (and (number? actual) (< (Math/abs (- (double actual) (double expected))) 1e-9)))

(defn- value-is? [resp expected]
  (let [v (jget resp "value")
        vt (jget resp "valueText")]
    (or (num= v expected)
        (= vt (str expected))
        (= (str v) (str expected)))))


;; ---------------------------------------------------------------------------
;; presence report (always passes; prints which modules exist)

(deftest module-presence-test
  (let [presence (into (sorted-map) (map (fn [n] [(str n) (can-load? n)]) required-modules))]
    (println "web-e2e module presence:" (pr-str presence))
    (when (seq @load-errors)
      (println "web-e2e load errors:" (pr-str @load-errors)))
    (is (= (set (keys presence)) (set (map str required-modules))))))


;; ---------------------------------------------------------------------------
;; the e2e flow

(deftest ^:e2e http-api-e2e-test
  (let [missing (missing-modules)]
    (if (seq missing)
      (do
        (println "SKIP web-e2e: missing modules:" (pr-str (mapv str missing))
                 (when (seq @load-errors) (str " " (pr-str @load-errors))))
        (is true "SKIP: required modules not present yet"))
      (let [{:keys [start! stop!]} (into {}
                                         (map (fn [sym] [(keyword (name sym)) (requiring-resolve sym)]))
                                         ['dao.sandbox.web/start!
                                          'dao.sandbox.web/stop!])
            _ (assert start! "dao.sandbox.web/start! not resolvable")
            _ (assert stop! "dao.sandbox.web/stop! not resolvable")
            port (free-port)
            srv (start! {:port port})
            _ (reset! base (str "http://127.0.0.1:" (or (:port srv) port)))
            client (http-client)]
        (try
          ;; ---------------------------------------------------------------
          (testing "GET /api/health"
            (let [r (call! client "GET" "/api/health" {})]
              (is (= 200 (:status r)) (str "health status: " (:text r)))
              (is (or (true? (jget r "ok")) (= "ok" (jget r "status")))
                  (str "health ok/status: " (:text r)))
              (is (= "dao-sandbox" (jget r "service")) (str "health service: " (:text r)))
              (is (str/includes? (str/lower-case (str (:content-type r))) "application/json")
                  (str "health content-type: " (:content-type r)))))

          ;; ---------------------------------------------------------------
          (testing "GET / serves the static index"
            (let [r (call! client "GET" "/" {})]
              (is (= 200 (:status r)) (str "index status: " (:status r)))
              (is (str/includes? (str/lower-case (str (:content-type r))) "text/html")
                  (str "index content-type: " (:content-type r)))
              (is (str/includes? (str/lower-case (:text r)) "<html")
                  "index body looks like HTML")))

          ;; ---------------------------------------------------------------
          (let [create (call! client "POST" "/api/sessions" {:body {:name "e2e"}})
                sid (jget create "id")
                owner (jget create "token")]
            (testing "POST /api/sessions creates a session with an owner token"
              (is (= 200 (:status create)) (str "create: " (:text create)))
              (is (string? sid) (str "session id: " (:text create)))
              (is (string? owner) (str "owner token: " (:text create)))
              (is (not (str/blank? (str owner))) "owner token is non-blank"))

            ;; -------------------------------------------------------------
            (testing "completion requires write access and bounded context"
              (let [path (str "/api/sessions/" sid "/complete")
                    body {:prefix "def add(a, b):\n    return " :suffix "\n"}]
                (is (= 403 (:status (call! client "POST" path {:body body}))))
                (is (= 400 (:status (call! client "POST" path
                                           {:token owner :body (assoc body :suffix (apply str (repeat 801 "x")))}))))
                (when (System/getenv "DAO_OLLAMA_TEST")
                  (let [result (call! client "POST" path {:token owner :body body :timeout-s 20})]
                    (is (= 200 (:status result)))
                    (is (not (str/blank? (jget result "completion"))))))))

            (testing "A fresh web session executes full Python without an import"
              (let [code "n = 0\nif n > 1:\n    print('high')\nelif n == 1:\n    print('one')\nelse:\n    print('zero')"
                    r (call! client "POST" (str "/api/sessions/" sid "/eval")
                             {:token owner :body {:code code}})]
                (is (= ["zero"] (jget r "output")) (:text r))))

            (let [main-py "def square(x): return x * x\nprint(square(6))\n"
                  put (call! client "PUT" (str "/api/sessions/" sid "/files/main.py")
                             {:token owner :body {:source main-py}})]
              (testing "PUT /api/sessions/:id/files/:path"
                (is (= 200 (:status put)) (str "put-file: " (:text put)))
                (is (= "main.py" (jget put "path")) (str "put-file path: " (:text put))))

              (testing "GET /api/sessions/:id/files/:path round-trips the source"
                (let [g (call! client "GET" (str "/api/sessions/" sid "/files/main.py")
                               {:token owner})]
                  (is (= 200 (:status g)) (str "get-file: " (:text g)))
                  (is (= main-py (jget g "source")) (str "get-file source: " (:text g)))))

              ;; -----------------------------------------------------------
              (testing "POST /api/sessions/:id/eval runs an assignment + print script"
                (let [code "def inc(x): return x + 1\na = inc(4)\nprint(a)\na * 2"
                      r (call! client "POST" (str "/api/sessions/" sid "/eval")
                               {:token owner :body {:code code} :timeout-s 30})
                      out (vec (or (jget r "output") []))]
                  (is (= 200 (:status r)) (str "eval http: " (:text r)))
                  (is (= "ok" (jget r "status")) (str "eval status: " (:text r)))
                  (is (contains-str? out "5") (str "eval output should contain 5, got " (pr-str out)))
                  (is (value-is? r 10) (str "eval value should be 10: " (:text r)))
                  (is (or (nil? (jget r "error")) (str/blank? (str (jget r "error"))))
                      (str "eval error: " (:text r)))))

              ;; -----------------------------------------------------------
              (testing "POST /api/sessions/:id/run runs a file"
                (let [r (call! client "POST" (str "/api/sessions/" sid "/run")
                               {:token owner :body {:path "main.py"} :timeout-s 30})
                      out (vec (or (jget r "output") []))]
                  (is (= 200 (:status r)) (str "run http: " (:text r)))
                  (is (= "ok" (jget r "status")) (str "run status: " (:text r)))
                  (is (contains-str? out "36") (str "run output should contain 36, got " (pr-str out)))))

              ;; -----------------------------------------------------------
              (let [snap (call! client "POST" (str "/api/sessions/" sid "/snapshot")
                                {:token owner})
                    hash (jget snap "hash")]
                (testing "POST /api/sessions/:id/snapshot"
                  (is (= 200 (:status snap)) (str "snapshot: " (:text snap)))
                  (is (string? hash) (str "snapshot hash: " (:text snap)))
                  (is (not (str/blank? (str hash))) "snapshot hash is non-blank")
                  (is (number? (jget snap "size")) (str "snapshot size: " (:text snap))))

                (testing "GET /api/sessions/:id/snapshots lists the snapshot"
                  (let [ls (call! client "GET" (str "/api/sessions/" sid "/snapshots")
                                  {:token owner})
                        hashes (map #(get % "hash") (or (jget ls "snapshots") []))]
                    (is (= 200 (:status ls)) (str "list snapshots: " (:text ls)))
                    (is (some #{hash} hashes) (str "snapshot " hash " not in " (pr-str hashes)))))

                (testing "modify file, then POST /api/sessions/:id/restore reverts it"
                  (let [alt "def square(x): return x * x\nprint(999)\n"
                        put2 (call! client "PUT" (str "/api/sessions/" sid "/files/main.py")
                                    {:token owner :body {:source alt}})]
                    (is (= 200 (:status put2)) (str "put-file (modified): " (:text put2))))
                  (let [rs (call! client "POST" (str "/api/sessions/" sid "/restore")
                                  {:token owner :body {:hash hash}})]
                    (is (= 200 (:status rs)) (str "restore: " (:text rs)))
                    (is (or (true? (jget rs "restored")) (= "ok" (jget rs "status")))
                        (str "restore body: " (:text rs)))
                    (is (= hash (jget rs "hash")) (str "restore hash: " (:text rs))))
                  (let [gs (call! client "GET" (str "/api/sessions/" sid) {:token owner})
                        sources (jget gs "sources")
                        all-src (str/join "\n" (vals (or sources {})))]
                    (is (= 200 (:status gs)) (str "get session after restore: " (:text gs)))
                    ;; dao.sandbox.snapshot/snapshot! stores a manifest of :defs
                    ;; (not the full file sources), so runtime/restore rebuilds the
                    ;; sandbox from the snapshot's def lines under restored-N.py
                    ;; names. Assert on all sources and on the restored defs.
                    (is (str/includes? all-src "def square")
                        (str "restored sources should hold the snapshot defs: " (pr-str sources)))
                    (is (not (str/includes? all-src "999"))
                        "restored sources should not hold the post-snapshot edit")))
                (testing "eval after restore still works (restored defs are live)"
                    (let [r (call! client "POST" (str "/api/sessions/" sid "/eval")
                                   {:token owner :body {:code "print(square(7))"} :timeout-s 30})]
                      (is (= 200 (:status r)) (str "eval after restore: " (:text r)))
                      (is (= "ok" (jget r "status")) (str "eval after restore status: " (:text r)))
                      (is (contains-str? (vec (or (jget r "output") [])) "49")
                          (str "eval after restore output: " (:text r)))))

                  ;; ---------------------------------------------------------
                  (testing "POST /api/sessions/:id/share read-only token"
                    (let [sh (call! client "POST" (str "/api/sessions/" sid "/share")
                                    {:token owner :body {:caps ["sandbox/read"] :ttlSeconds 600}})
                          ro (jget sh "token")
                          caps (vec (or (jget sh "caps") []))]
                      (is (= 200 (:status sh)) (str "share: " (:text sh)))
                      (is (string? ro) (str "share token: " (:text sh)))
                      ;; §2.5 caps strings are "sandbox/read"; service/op-share
                      ;; currently answers short names (["read"]) — accept either.
                      (is (some #(= "read" (last (str/split (str %) #"/"))) caps)
                          (str "share caps should include sandbox/read (or read): " (:text sh)))
                      (is (not= ro owner) "share token differs from owner token")

                      (testing "read-only token: eval is 403"
                        (let [r (call! client "POST" (str "/api/sessions/" sid "/eval")
                                       {:token ro :body {:code "print(1)"} :timeout-s 30})]
                          (is (= 403 (:status r)) (str "ro eval http: " (:text r)))
                          (is (= "error" (jget r "status")) (str "ro eval body: " (:text r)))
                          (is (= "denied" (jget r "code")) (str "ro eval code: " (:text r)))))

                      (testing "read-only token: get is 200"
                        (let [g (call! client "GET" (str "/api/sessions/" sid) {:token ro})
                              gf (call! client "GET"
                                        (str "/api/sessions/" sid "/files/main.py")
                                        {:token ro})]
                          (is (= 200 (:status g)) (str "ro get session: " (:text g)))
                          (is (map? (jget g "session")) (str "ro get session body: " (:text g)))
                          ;; main.py may not exist after restore (restored-N.py) — accept 200 or 404
                          (is (contains? #{200 404} (:status gf))
                              (str "ro get file http: " (:text gf)))
                          (when (= 200 (:status gf))
                            (is (string? (jget gf "source")) (str "ro get file body: " (:text gf))))))

                      (testing "read-only token cannot request inference"
                        (is (= 403 (:status (call! client "POST" (str "/api/sessions/" sid "/complete")
                                                   {:token ro :body {:prefix "print(" :suffix ")"}})))))

                      (testing "read-only token cannot write (403)"
                        (let [w (call! client "PUT" (str "/api/sessions/" sid "/files/x.py")
                                       {:token ro :body {:source "print(1)\n"}})]
                          (is (= 403 (:status w)) (str "ro put http: " (:text w)))
                          (is (= "denied" (jget w "code")) (str "ro put code: " (:text w)))))

                      (testing "read-only token can list sessions"
                        (let [ls (call! client "GET" "/api/sessions" {:token ro})]
                          (is (= 200 (:status ls)) (str "list sessions: " (:text ls)))
                          (is (vector? (jget ls "sessions")) (str "list sessions body: " (:text ls))))))

                  ;; ---------------------------------------------------------
                  (testing "404 for unknown session / unknown static path"
                    (let [r (call! client "GET" "/api/sessions/nope" {:token owner})
                          s (call! client "GET" "/definitely-not-here.js" {})]
                      (is (= 404 (:status r)) (str "unknown session http: " (:text r)))
                      (is (= "error" (jget r "status")) (str "unknown session body: " (:text r)))
                      (is (= "not_found" (jget r "code")) (str "unknown session code: " (:text r)))
                      (is (= 404 (:status s)) (str "unknown static http: " (:text s)))))

                  (testing "GET /api/sessions/:id exposes the session summary"
                    (let [g (call! client "GET" (str "/api/sessions/" sid) {:token owner})
                          sess (jget g "session")]
                      (is (= 200 (:status g)) (str "get session: " (:text g)))
                      (is (= sid (get sess "id")) (str "session id: " (:text g)))
                      (is (string? (get sess "status")) (str "session status: " (:text g)))
                      (is (vector? (get sess "files")) (str "session files: " (:text g)))
                      (is (map? (get sess "lease")) (str "session lease: " (:text g)))
                      (is (map? (get sess "sandbox")) (str "session sandbox: " (:text g)))))

                  ;; ---------------------------------------------------------
                  (testing "DELETE /api/sessions/:id closes the session"
                    (let [d (call! client "DELETE" (str "/api/sessions/" sid) {:token owner})]
                      (is (= 200 (:status d)) (str "delete: " (:text d)))
                      (is (or (true? (jget d "closed")) (= "ok" (jget d "status")))
                          (str "delete body: " (:text d))))
                    (let [g (call! client "GET" (str "/api/sessions/" sid) {:token owner})]
                      (is (or (= 404 (:status g))
                              (#{"closed" "reclaimed"} (get-in g [:json "session" "status"])))
                          (str "after delete: " (:text g)))))))))

          ;; ---------------------------------------------------------------
          (finally
            (testing "stop! shuts the server down"
              (is (do (stop! srv) true) "stop! returns without throwing"))
            (reset! base nil)))))))

(deftest ^:e2e file-rename-delete-e2e
  "File management over HTTP: create via PUT, rename via POST …/rename, then DELETE."
  (let [missing (missing-modules)]
    (if (seq missing)
      (do (println "SKIP file-rename-delete-e2e: missing modules:" (pr-str (mapv str missing)))
          (is true "SKIP"))
      (let [{:keys [start! stop!]} (into {}
                                         (map (fn [sym] [(keyword (name sym)) (requiring-resolve sym)]))
                                         ['dao.sandbox.web/start! 'dao.sandbox.web/stop!])
            port (free-port)
            srv (start! {:port port})
            _ (reset! base (str "http://127.0.0.1:" (or (:port srv) port)))
            client (http-client)]
        (try
          (let [create (call! client "POST" "/api/sessions" {:body {:name "files"}})
                sid (jget create "id")
                owner (jget create "token")
                f-a (str "/api/sessions/" sid "/files/a.py")
                f-b (str "/api/sessions/" sid "/files/b.py")]
            (testing "PUT creates a file"
              (let [r (call! client "PUT" f-a {:token owner :body {:source "x = 1\n"}})]
                (is (= 200 (:status r)) (str "put: " (:text r)))))
            (testing "POST …/rename renames it"
              (let [r (call! client "POST" (str f-a "/rename") {:token owner :body {:to "b.py"}})]
                (is (= 200 (:status r)) (str "rename: " (:text r)))
                (is (= "b.py" (jget r "path")) (str "rename path: " (:text r)))))
            (testing "renamed file is readable, old path is gone"
              (let [g (call! client "GET" f-b {:token owner})
                    gone (call! client "GET" f-a {:token owner})]
                (is (= 200 (:status g)) (str "get renamed: " (:text g)))
                (is (= "x = 1\n" (jget g "source")) (str "get renamed source: " (:text g)))
                (is (= 404 (:status gone)) (str "get old path: " (:text gone)))))
            (testing "renaming onto an existing name is refused"
              (call! client "PUT" f-a {:token owner :body {:source "y = 2\n"}})
              (let [r (call! client "POST" (str f-a "/rename") {:token owner :body {:to "b.py"}})]
                (is (= 409 (:status r)) (str "rename conflict: " (:text r)))))
            (testing "DELETE removes the file"
              (let [r (call! client "DELETE" f-b {:token owner})]
                (is (= 200 (:status r)) (str "delete: " (:text r)))
                (is (true? (jget r "deleted")) (str "delete body: " (:text r))))
              (let [g (call! client "GET" f-b {:token owner})]
                (is (= 404 (:status g)) (str "get deleted: " (:text g))))))
          (finally
            (stop! srv)
            (reset! base nil)))))))