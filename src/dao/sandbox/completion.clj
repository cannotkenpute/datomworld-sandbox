(ns dao.sandbox.completion
  "Fixed local model, bounded fill-in-the-middle request. No editor text is logged."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util.concurrent Semaphore]))

(def model "qwen2.5-coder:0.5b-base")
(defonce ^:private client (HttpClient/newHttpClient))
(defonce ^:private slots (Semaphore. 2))

(defn payload [prefix suffix]
  {:model model :raw true :stream false :keep_alive "15m"
   :prompt (str "<|fim_prefix|>" prefix "<|fim_suffix|>" suffix "<|fim_middle|>")
   :options {:temperature 0 :num_predict 40 :num_ctx 4096
             :stop ["\n" "<|endoftext|>" "<|fim_prefix|>" "<|fim_suffix|>" "<|fim_middle|>"]}})

(defn clean [text suffix]
  (let [line (str/trimr (first (str/split (or text "") #"[\r\n]|<\|" 2)))
        tail (first (str/split suffix #"[\r\n]" 2))
        overlap (some #(when (str/ends-with? line (subs tail 0 %)) %)
                      (range (min (count line) (count tail)) 0 -1))]
    (if (or (str/blank? line) (str/includes? line "```")) ""
        (subs line 0 (- (count line) (or overlap 0))))))

(defn suggest [prefix suffix]
  (if-not (.tryAcquire slots) ""
    (try
      (let [req (-> (HttpRequest/newBuilder (URI/create "http://127.0.0.1:11434/api/generate"))
                    (.timeout (Duration/ofSeconds 12))
                    (.header "Content-Type" "application/json")
                    (.POST (HttpRequest$BodyPublishers/ofString (json/write-str (payload prefix suffix))))
                    .build)
            res (.send ^HttpClient client req (HttpResponse$BodyHandlers/ofString))]
        (when-not (= 200 (.statusCode res)) (throw (ex-info "Ollama unavailable" {})))
        (clean (get (json/read-str (.body res)) "response") suffix))
      (finally (.release slots)))))
