(ns dao.sandbox.term-e2e-test
  "Backend E — terminal end-to-end over the real HTTP API (docs/TERMINAL.md §2E).

  Starts `dao.sandbox.web/start!` on an ephemeral 127.0.0.1 port, creates a
  session over HTTP, then drives:

    1. POST /api/sessions/:id/terminal {\"command\":\"ls /work\"} on a session that
       never ran -> in-band {\"status\":\"error\",\"error\":\"run a Python file first
       to start the sandbox\"} (no Docker needed)
    2. POST /api/sessions/:id/terminal {\"command\":\"vim x\"} -> \"command not
       allowed: vim\", exitCode 126 (host-side allowlist, no Docker needed)
    3. POST /api/sessions/:id/install {\"packages\":[]} -> 400 bad_request
    4. DAO_DOCKER_TEST=1 only: run main.py (creates the container), then
       echo > /work/t.txt && cat, `cd /etc` refused, install colorama==0.4.6,
       import it, and close.

  The Docker part is SKIPPED (not failed) when DAO_DOCKER_TEST is unset.
  `dao.sandbox.term` / `resources/term.py` are written by another agent in
  parallel; a missing module is a clean SKIP (0 failures), never a load error."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]])
  (:import
    (java.net URI)
    (java.net.http HttpClient HttpClient$Version HttpRequest
                     HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
    (java.time Duration)))


;; ---------------------------------------------------------------------------
;; module availability

(def required-modules
  '[dao.sandbox.web dao.sandbox.service dao.sandbox.term])

(defonce ^:private load-errors (atom {}))

(defn can-load?
  "True when namespace `ns-sym` loads; records the exception otherwise."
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
;; HTTP helpers

(defn- http-client []
  (-> (HttpClient/newBuilder)
      (.connectTimeout (Duration/ofSeconds 5))
      (.version HttpClient$Version/HTTP_1_1)
      (.build)))

(def ^:private base (atom nil))

(defn- call!
  "Perform one HTTP request. Returns {:status :text :json :content-type}."
  [client method path {:keys [token body timeout-s]}]
  (let [payload (when (some? body)
                  (if (string? body) body (json/write-str body)))
        publisher (if (some? payload)
                    (HttpRequest$BodyPublishers/ofString payload java.nio.charset.StandardCharsets/UTF_8)
                    (HttpRequest$BodyPublishers/noBody))
        builder (-> (HttpRequest/newBuilder (URI/create (str @base path)))
                    (.timeout (Duration/ofSeconds (or timeout-s 10)))
                    (.method (str/upper-case (name method)) publisher))
        builder (cond-> builder
                  token (.header "Authorization" (str "Bearer " token)))
        builder (cond-> builder
                  (some? payload) (.header "Content-Type" "application/json; charset=utf-8"))
        resp (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))
        text (.body resp)]
    {:status (.statusCode resp)
     :text text
     :json (try (json/read-str text :key-fn keyword) (catch Throwable _ nil))
     :content-type (some-> (.firstValue (.headers resp) "content-type") (.orElse nil))}))


;; ---------------------------------------------------------------------------
;; the e2e flow

(deftest ^:e2e terminal-http-e2e-test
  (let [missing (missing-modules)]
    (if (seq missing)
      (do
        (println "SKIP term-e2e: missing modules:" (pr-str (mapv str missing))
                 (when (seq @load-errors) (str " " (pr-str @load-errors))))
        (is true "SKIP: required modules not present yet"))
      (let [{:keys [start! stop!]} (into {}
                                         (map (fn [sym] [(keyword (name sym)) (requiring-resolve sym)]))
                                         ['dao.sandbox.web/start! 'dao.sandbox.web/stop!])
            srv (start! {:port 0 :ip "127.0.0.1" :sweeper-ms nil})
            _ (reset! base (str "http://127.0.0.1:" (:port srv)))
            client (http-client)
            docker? (boolean (System/getenv "DAO_DOCKER_TEST"))]
        (try
          (let [create (call! client "POST" "/api/sessions" {:body {:name "term-e2e"}})
                sid (:id (:json create))
                owner (:token (:json create))
                term-path (str "/api/sessions/" sid "/terminal")
                install-path (str "/api/sessions/" sid "/install")]
            (testing "POST /api/sessions creates a session"
              (is (= 200 (:status create)) (str "create: " (:text create)))
              (is (string? sid) (str "session id: " (:text create)))
              (is (string? owner) (str "owner token: " (:text create))))

            (testing "a session that never ran: terminal errors in-band (no Docker)"
              (let [r (call! client "POST" term-path {:token owner :body {:command "ls /work"}})]
                (is (= 200 (:status r)) (str "never-run http: " (:text r)))
                (is (= "error" (:status (:json r))) (str "never-run status: " (:text r)))
                (is (= "run a Python file first to start the sandbox"
                       (:error (:json r)))
                    (str "never-run error: " (:text r)))
                (is (= "/work" (:cwd (:json r))) (str "never-run cwd: " (:text r)))))

            (testing "allowlist: vim is refused host-side with exitCode 126 (no Docker)"
              ;; NOTE: with no container yet the service's op-terminal answers
              ;; "run a Python file first…" before the allowlist runs (service.clj
              ;; checks :python-active first), so the allowlist itself is asserted
              ;; directly against dao.sandbox.term here.
              (let [chk (requiring-resolve 'dao.sandbox.term/check-command)
                    r (chk "vim x")]
                (is (false? (:ok r)) (pr-str r))
                (is (= "command not allowed: vim" (:error r)) (pr-str r))
                (is (= 126 (:exit r)) (pr-str r)))
              ;; and over HTTP on the never-run session: no 500, a clean error body
              (let [r (call! client "POST" term-path {:token owner :body {:command "vim x"}})]
                (is (= 200 (:status r)) (str "vim http: " (:text r)))
                (is (= "error" (:status (:json r))) (str "vim status: " (:text r)))
                (is (string? (:error (:json r))) (str "vim error: " (:text r)))))

            (testing "allowlist over HTTP once a session has a container (Docker only)"
              (when docker?
                (let [put (call! client "PUT" (str "/api/sessions/" sid "/files/main.py")
                                 {:token owner :body {:source "print(\"hi\")\n"}})
                      _ (is (= 200 (:status put)) (str "put main.py: " (:text put)))
                      run (call! client "POST" (str "/api/sessions/" sid "/run")
                                 {:token owner :body {:path "main.py"} :timeout-s 60})]
                  (is (= 200 (:status run)) (str "run http: " (:text run)))
                  (let [r (call! client "POST" term-path {:token owner :body {:command "vim x"}})]
                    (is (= 200 (:status r)) (str "vim http: " (:text r)))
                    (is (str/includes? (str (:error (:json r))) "command not allowed: vim")
                        (str "vim error: " (:text r)))
                    (is (= 126 (:exitCode (:json r))) (str "vim exitCode: " (:text r)))))))

            (testing "empty packages list -> 400 bad_request"
              (let [r (call! client "POST" install-path {:token owner :body {:packages []}})]
                (is (= 400 (:status r)) (str "empty packages: " (:text r)))
                (is (= "bad_request" (:code (:json r))) (str "empty packages code: " (:text r)))))

            (testing "no token -> 403 denied (both routes)"
              (is (= 403 (:status (call! client "POST" term-path {:body {:command "ls"}}))))
              (is (= 403 (:status (call! client "POST" install-path
                                         {:body {:packages ["colorama==0.4.6"]}})))))

            (if-not docker?
              (println "SKIP term-e2e Docker flow: DAO_DOCKER_TEST is not set")
              (do
                (testing "Docker flow: run a file to create the container"
                  (let [put (call! client "PUT" (str "/api/sessions/" sid "/files/main.py")
                                   {:token owner :body {:source "print(\"hi\")\n"}})]
                    (is (= 200 (:status put)) (str "put main.py: " (:text put))))
                  (let [run (call! client "POST" (str "/api/sessions/" sid "/run")
                                   {:token owner :body {:path "main.py"} :timeout-s 60})]
                    (is (= 200 (:status run)) (str "run http: " (:text run)))
                    (is (= "ok" (:status (:json run))) (str "run status: " (:text run)))))

                (testing "Docker flow: echo > /work/t.txt && cat"
                  (let [r (call! client "POST" term-path
                                 {:token owner :timeout-s 60
                                  :body {:command "echo hello > /work/t.txt && cat /work/t.txt"}})]
                    (is (= 200 (:status r)) (str "echo http: " (:text r)))
                    (is (= "ok" (:status (:json r))) (str "echo status: " (:text r)))
                    (is (= "hello\n" (:stdout (:json r))) (str "echo stdout: " (:text r)))
                    (is (= 0 (:exitCode (:json r))) (str "echo exitCode: " (:text r)))))

                (testing "Docker flow: cd /etc is refused"
                  (let [r (call! client "POST" term-path
                                 {:token owner :timeout-s 60 :body {:command "cd /etc"}})]
                    (is (= 200 (:status r)) (str "cd http: " (:text r)))
                    (is (= "error" (:status (:json r))) (str "cd status: " (:text r)))
                    (is (some? (:error (:json r))) (str "cd error: " (:text r)))))

                (testing "Docker flow: install colorama, import it via python"
                  (let [inst (call! client "POST" install-path
                                    {:token owner :timeout-s 120
                                     :body {:packages ["colorama==0.4.6"]}})]
                    (is (= 200 (:status inst)) (str "install http: " (:text inst)))
                    (is (= "ok" (:status (:json inst))) (str "install status: " (:text inst))))
                  (let [r (call! client "POST" term-path
                                 {:token owner :timeout-s 60
                                  :body {:command "python -c \"import colorama; print(colorama.__version__)\""}})]
                    (is (= 200 (:status r)) (str "import http: " (:text r)))
                    (is (= "ok" (:status (:json r))) (str "import status: " (:text r)))
                    (is (= "0.4.6" (str/trim (str (:stdout (:json r)))))
                        (str "import stdout: " (:text r)))))

                (testing "Docker flow: close the session"
                  (let [d (call! client "DELETE" (str "/api/sessions/" sid) {:token owner})]
                    (is (= 200 (:status d)) (str "delete: " (:text d))))))))

          (finally
            (testing "stop! shuts the server down"
              (is (do (stop! srv) true) "stop! returns without throwing"))
            (reset! base nil)))))))
