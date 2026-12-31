(ns dao.sandbox.python
  "Web-only CPython execution. Never run a submitted script on the host."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

(defn validate! [cores storage]
  (when-not (and (integer? cores) (<= 1 cores 4)
                 (integer? storage) (<= 16 storage 4096))
    (throw (ex-info "cpuCores must be 1–4 and storageMb 16–4096 (integers)" {}))))

(defn needed? [session code]
  (or (= :cpython (:runtime session))
      (:python-active session)
      (contains? (get-in session [:sandbox :sandbox/files]) "requirements.txt")
      (re-find #"(?m)(?:^|[;:])\s*(?:import\b|from\s+\S+\s+import\b)|\b(?:input|open|__import__)\s*\(" code)))

(defn- controller [request]
  (let [script (.getAbsolutePath (io/file (io/resource "box.py")))
        {:keys [exit out err]} (shell/sh "/usr/bin/python3" "-I" script :in (json/write-str request))]
    (when-not (zero? exit) (throw (ex-info (str "Python controller failed: " (str/trim err)) {})))
    (json/read-str out :key-fn keyword)))

(defn stop! [session]
  (when (:python-active session)
    (try (controller {:name (:python-name session) :stop true})
         (catch Exception e (binding [*out* *err*] (println "Container cleanup:" (ex-message e)))))))

(defn evaluate [session code path]
  (let [start (System/currentTimeMillis)
        result (try
                 (controller {:name (:python-name session) :active (boolean (:python-active session))
                              :cpuCores (:cpuCores session) :storageMb (:storageMb session)
                              :files (get-in session [:sandbox :sandbox/files]) :code code :path path
                              :packages (:python-packages session)})
                 (catch Exception e {:error (ex-message e)}))]
    [(assoc session :python-active (boolean (:active result)) :python-packages (:packages result))
     (assoc result :status (if (= "ok" (:status result)) :ok :error)
                   :ms (- (System/currentTimeMillis) start))]))