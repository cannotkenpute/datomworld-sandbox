(ns dao.sandbox.completion
  "Fill-in-the-middle code completion with pluggable providers: a local Ollama
   model (default), an OpenAI-compatible /chat/completions endpoint, or the
   Anthropic Messages API. Editor text is never logged and never leaves the box
   except in the bounded completion request."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util.concurrent Semaphore]))

(def default-model "qwen2.5-coder:0.5b-base")
(defonce ^:private client (HttpClient/newHttpClient))
(defonce ^:private slots (Semaphore. 2))

(defn clean [text suffix]
  (let [line (str/trimr (first (str/split (or text "") #"[\r\n]|<\|" 2)))
        tail (first (str/split suffix #"[\r\n]" 2))
        overlap (some #(when (str/ends-with? line (subs tail 0 %)) %)
                      (range (min (count line) (count tail)) 0 -1))]
    (if (or (str/blank? line) (str/includes? line "```")) ""
        (subs line 0 (- (count line) (or overlap 0))))))

(defn- fim-prompt [prefix suffix]
  (str "<|fim_prefix|>" prefix "<|fim_suffix|>" suffix "<|fim_middle|>"))

(defn payload
  "Default Ollama FIM request body (kept public for tests/inspection)."
  [prefix suffix]
  {:model default-model :raw true :stream false :keep_alive "15m"
   :prompt (fim-prompt prefix suffix)
   :options {:temperature 0 :num_predict 40 :num_ctx 4096
             :stop ["\n" "<|endoftext|>" "<|fim_prefix|>" "<|fim_suffix|>" "<|fim_middle|>"]}})

(defn- post! [url headers body timeout-ms]
  (let [base (-> (HttpRequest/newBuilder (URI/create url))
                 (.timeout (Duration/ofMillis timeout-ms))
                 (.header "Content-Type" "application/json")
                 (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body))))
        req (reduce (fn [b [k v]] (.header ^java.net.http.HttpRequest$Builder b k v)) base headers)
        res (.send ^HttpClient client (.build req) (HttpResponse$BodyHandlers/ofString))]
    (when-not (= 200 (.statusCode res))
      (throw (ex-info (str "completion endpoint HTTP " (.statusCode res)) {})))
    (json/read-str (.body res))))

(defn- ollama-complete [prefix suffix {:keys [base-url model]}]
  (let [url (str (or base-url "http://127.0.0.1:11434") "/api/generate")
        body (assoc (payload prefix suffix) :model (or model default-model))]
    (get (post! url [] body 12000) "response")))

(defn- openai-complete [prefix suffix {:keys [base-url model api-key] :as cfg}]
  (let [url (str (or base-url "https://api.openai.com/v1") "/chat/completions")
        body {:model (or model "gpt-4o-mini") :temperature 0 :max_tokens 40
              :messages [{:role "user" :content (fim-prompt prefix suffix)}]}
        headers (cond-> []
                  api-key (conj ["Authorization" (str "Bearer " api-key)]))]
    (-> (post! url headers body 15000) (get "choices") first (get "message") (get "content"))))

(defn- anthropic-complete [prefix suffix {:keys [base-url model api-key]}]
  (let [url (str (or base-url "https://api.anthropic.com") "/v1/messages")
        body {:model (or model "claude-3-5-haiku-latest") :max_tokens 40 :temperature 0
              :system "You complete code in the middle (fill-in-middle). Output only the missing code, no prose."
              :messages [{:role "user" :content (fim-prompt prefix suffix)}]}
        headers [["x-api-key" (or api-key "")] ["anthropic-version" "2023-06-01"]]]
    (-> (post! url headers body 20000) (get "content") first (get "text"))))

(defn suggest-with
  "Return a completion string for [prefix suffix] using `config`
   {:provider :ollama|:openai|:anthropic :base-url s :api-key s :model s}.
   Returns \"\" on any failure (a missing completion is never an error)."
  [prefix suffix config]
  (if-not (.tryAcquire slots) ""
    (try
      (let [provider (or (:provider config) :ollama)
            text (case provider
                   :ollama (ollama-complete prefix suffix config)
                   :openai (openai-complete prefix suffix config)
                   :anthropic (anthropic-complete prefix suffix config)
                   (throw (ex-info (str "unknown provider " provider) {})))]
        (clean (or text "") suffix))
      (catch Exception _ "")
      (finally (.release slots)))))

(defn suggest
  "Default local Ollama completion (back-compat)."
  [prefix suffix]
  (suggest-with prefix suffix {:provider :ollama}))