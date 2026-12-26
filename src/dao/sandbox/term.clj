(ns dao.sandbox.term
  "Host-side terminal: allowlist, path rules, and the term.py controller call.
   Guest commands never run on the host."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; allowlist (§1)

(def allowed-commands
  "Commands a guest shell line may start, per segment. Everything else is refused
   host-side before the controller is called (term.py enforces the same list)."
  #{"ls" "cat" "cp" "mv" "rm" "mkdir" "rmdir" "touch" "echo" "head" "tail" "wc"
    "grep" "sed" "awk" "sort" "uniq" "cut" "tr" "find" "pwd" "cd" "env" "date"
    "which" "python" "python3" "pip" "pip3" "sh" "bash" "true" "false" "test"
    "printf" "tee" "xargs" "chmod" "chown" "ln" "readlink" "realpath" "stat"
    "file" "diff" "tar" "gzip" "gunzip" "unzip" "curl" "wget" "git" "node"
    "npm" "make" "uname" "whoami" "id" "export"})

(def ^:private var-assignment
  "A leading `FOO=bar` prefix on a segment."
  #"[A-Za-z_][A-Za-z0-9_]*=(?:\"[^\"]*\"|'[^']*'|[^\s\"']*)")

(def ^:private redirection
  #"^(?:\d*>>?|\d*<<?|&>>?|\d*>&\d*|\d*<&)$")

(def ^:private cli-max-command
  "Hard ceiling for a command line, matching term.py's request validation."
  4000)

(defn- quoted-at
  "If a complete quoted string starts at the head of `s`, return it; else nil."
  [s]
  (let [c (first s)]
    (when (or (= c \") (= c \'))
      (re-find (if (= c \") #"\"(?:[^\"\\]|\\.)*\"" #"'[^']*'") s))))

(defn- bad-command
  "Throw the contract's {:code :bad-command} ex-info; the message is the reason."
  [msg]
  (throw (ex-info msg {:code :bad-command})))

;; ---------------------------------------------------------------------------
;; parser

(defn- split-segments
  "Split `command` on the operator words `&&`, `||`, `;`, `&`, `|` when they sit
   outside quotes. Runs of shell whitespace collapse and are trimmed the way
   `sh -c` would see them, so `a&&b` and `a && b` parse alike."
  [command]
  (let [n (count command)]
    (loop [i 0 buf [] op nil segs []]
      (if (>= i n)
        (let [segs (if (or (seq buf) op) (conj segs [(str/trim (apply str buf)) op]) segs)]
          segs)
        (let [c (.charAt command i)
              rest (subs command i)]
          (cond
            ;; quoted string: verbatim, quotes kept
            (or (= c \") (= c \'))
            (if-let [m (quoted-at rest)]
              (recur (+ i (count m)) (conj buf m) op segs)
              (bad-command (str "unterminated quote at " i)))

            (= c \\)
            (if (< (inc i) n)
              (recur (+ i 2) (conj buf c (.charAt command (inc i))) op segs)
              (recur n (conj buf c) op segs))

            (or (= c \space) (= c \tab) (= c \newline))
            (recur (inc i) (if (and (seq buf) (not= \space (peek buf))) (conj buf \space) buf) op segs)

            ;; operator words, longest match first
            (str/starts-with? rest "&&") (recur (+ i 2) [] "&&" (conj segs [(str/trim (apply str buf)) op]))
            (str/starts-with? rest "||") (recur (+ i 2) [] "||" (conj segs [(str/trim (apply str buf)) op]))
            (= c \;) (recur (inc i) [] ";" (conj segs [(str/trim (apply str buf)) op]))
            (= c \&) (recur (inc i) [] "&" (conj segs [(str/trim (apply str buf)) op]))
            (= c \|) (recur (inc i) [] "|" (conj segs [(str/trim (apply str buf)) op]))
            :else (recur (inc i) (conj buf c) op segs)))))))

(defn- expand-tilde-head
  "`cd~` is `cd ~` in sh; term.py's direct `cd` rule only matches a bare `cd`."
  [segment]
  (if (re-find #"^cd~" segment) (str "cd " (subs segment 2)) segment))

(def ^:private redir-op
  #"^\d*(?:>>?|<<?)|^&>>?|^&>\d+|^\d*>&\d*|^\d*<&\d*")

(defn- redirection-at
  "If `s` is a redirection operator at position 0 (followed by space or end),
   return it; otherwise nil."
  [s]
  (when-let [m (re-find redir-op s)]
    (when (or (= m (subs s 0 (count m)))
              (let [tail (subs s (count m))]
                (or (empty? tail) (re-find #"^\s" tail))))
      m)))

(defn- tokenise
  "Split one simple command into words, keeping quotes on the words that carried
   them (so `\"a;b\"` stays one word) and unbinding redirection operators from
   their neighbours."
  [segment]
  (let [segment (expand-tilde-head segment)
        n (count segment)]
    (loop [i 0 cur nil words []]
      (if (>= i n)
        (cond-> words cur (conj cur))
        (let [c (.charAt segment i)
              rest-s (subs segment i)
              rop (redirection-at rest-s)]
          (cond
            (or (= c \space) (= c \tab) (= c \newline))
            (recur (inc i) nil (cond-> words cur (conj cur)))

            ;; redirection ops are never the command head
            rop
            (if cur
              (recur (inc i) nil (conj words cur))
              (recur (+ i (count rop)) nil (conj words rop)))

            (or (= c \") (= c \'))
            (let [m (quoted-at rest-s)]
              (recur (+ i (count m)) (str (or cur "") m) words))

            (= c \\)
            (if (< (inc i) n)
              (recur (+ i 2) (str (or cur "") c (.charAt segment (inc i))) words)
              (recur n (str (or cur "") c) words))

            :else
            (recur (inc i) (str (or cur "") c) words)))))))

(defn- unquote-token
  "Drop one shell quoting layer from a word: leading/trailing quotes plus, for a
   quoted word, the quotes around the head token."
  [token]
  (if (and (> (count token) 1) (#{\" \'} (first token)) (= (first token) (last token)))
    (subs token 1 (dec (count token)))
    token))

(defn- head-token
  "Strip leading `VAR=value` assignments and redirections from a segment's
   tokens; the first remaining word is the command head."
  [tokens]
  (loop [[t & more] tokens]
    (cond
      (nil? t) nil
      (re-matches var-assignment t) (recur more)
      (re-matches redirection t) (if more (recur (rest more)) nil)
      :else (unquote-token t))))

(defn parse-segments
  "Split a command line into simple commands by && || ; | (not inside quotes).
   Returns [{:head \"ls\" :args …}] or throws {:code :bad-command}."
  [command]
  (when-not (string? command) (bad-command "command must be a string"))
  (let [^String command command]
    (when (zero? (count (str/trim command))) (bad-command "command is required"))
    (when (> (count command) cli-max-command) (bad-command "command is too long"))
    (when (str/includes? command (str (char 0))) (bad-command "NUL byte in command"))
    (let [raw (split-segments command)]
      (when (empty? raw) (bad-command "command is empty"))
      (vec (map-indexed
            (fn [idx [segment op]]
              (when (empty? segment)
                (bad-command (if (zero? idx)
                               "empty command"
                               (str "empty command after " (if op op "operator")))))
              (let [tokens (tokenise segment)
                    head (head-token tokens)
                    args (vec (map unquote-token (drop-while #(or (re-matches var-assignment %)
                                                                    (re-matches redirection %))
                                                             tokens)))]
                (when (nil? head)
                  (bad-command (str "no command word in segment: " segment)))
                {:head head :args (vec (rest args))}))
            raw)))))

(defn- head-of
  "Command name of a :head — `python3` rather than `/usr/bin/python3`."
  [head]
  (let [base (last (str/split head #"/"))]
    (if (str/blank? base) head base)))

(defn check-command
  "{:ok true} | {:ok false :error \"command not allowed: vim\" :exit 126}."
  [command]
  (let [result (try
                 (let [segments (parse-segments command)]
                   (some (fn [{:keys [head]}]
                           (let [name (head-of head)]
                             (when-not (contains? allowed-commands name)
                               {:ok false
                                :error (str "command not allowed: " name)
                                :exit 126})))
                         segments))
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :bad-command (:code (ex-data e)))
                     {:ok false :error (ex-message e) :exit 2}
                     (throw e))))]
    (or result {:ok true})))

;; ---------------------------------------------------------------------------
;; cwd

(def ^:private work-root "/work")
(def ^:private max-cwd 512)

(defn normalise-cwd
  "Resolve `path` against `cwd`, keeping it under /work; `~` → /work.
   Returns {:ok true :cwd \"/work/x\"} | {:ok false :error \"path escapes /work\"}."
  [cwd path]
  (let [path (if (nil? path) "" (str path))]
    (cond
      (str/includes? path (str (char 0)))
      {:ok false :error "NUL byte in path"}

      (> (count path) max-cwd)
      {:ok false :error (str "path is longer than " max-cwd " characters")}

      (str/blank? path)
      {:ok false :error "path is required"}

      :else
      (let [home? (or (= path "~") (str/starts-with? path "~/"))
            cwd-str (let [c (str/trim (str cwd))]
                      (if (str/starts-with? c "/") c work-root))
            rest-path (cond
                        (= path "~") ""
                        (str/starts-with? path "~/") (subs path 2)
                        :else path)
            ;; absolute path resolves from "/"; relative or ~ from /work (or cwd)
            start (if (str/starts-with? path "/")
                    (str "/" rest-path)
                    (str (if home? work-root cwd-str) "/" rest-path))
            segs (remove #(or (str/blank? %) (= "." %)) (str/split start #"/"))
            ;; walk with /work as the floor: a climb above it is refused unless
            ;; it never leaves /work (e.g. `cd ..` from /work → /work)
            climbed (loop [acc [] ss (seq segs) over? false]
                      (if (nil? ss)
                        [acc over?]
                        (let [s (first ss)]
                          (if (= ".." s)
                            (cond
                              (> (count acc) 1) (recur (pop acc) (next ss) over?)
                              (= 1 (count acc)) (recur acc (next ss) true) ; at /work floor
                              :else (recur acc (next ss) true))
                            (recur (conj acc s) (next ss) over?)))))
            [resolved over?] climbed
            result (str "/" (str/join "/" resolved))]
        (cond
          ;; a climb at the /work floor that leaves the path at /work stays put
          (and over? (= 1 (count resolved)) (= "work" (first resolved)))
          {:ok true :cwd work-root}

          (and over? (not= work-root result))
          {:ok false :error "path escapes /work"}

          (not= "work" (first resolved))
          {:ok false :error "path escapes /work"}

          (> (count result) max-cwd)
          {:ok false :error (str "path is longer than " max-cwd " characters")}

          :else
          {:ok true :cwd result})))))

;; ---------------------------------------------------------------------------
;; controller

(def ^:private controller-script "/usr/bin/python3")

(defn- script-path []
  (let [res (io/resource "term.py")]
    (when-not res
      (throw (ex-info "terminal controller script (resources/term.py) not found on the classpath" {})))
    (.getAbsolutePath (io/file res))))

(defn- error-result [msg & {:as extra}]
  (merge {:status :error :error msg} extra))

(defn- controller
  "Invoke term.py: one JSON request on stdin, one JSON object on stdout.
   Never throws — non-zero exit or unparseable output becomes
   {:status :error :error \"terminal controller: …\"}."
  [request]
  (let [start (System/currentTimeMillis)]
    (try
      (let [script (script-path)
            {:keys [exit out err]} (shell/sh controller-script "-I" script
                                             :in (json/write-str request))]
        (cond
          (not (zero? exit))
          (error-result (str "terminal controller: exit " exit ": "
                             (let [e (str/trim (str err))]
                               (if (str/blank? e) (str/trim (str out)) e))))
          :else
          (let [parsed (try (json/read-str (str/trim (str out)) :key-fn keyword)
                            (catch Exception e
                              (throw (ex-info (str "terminal controller: bad JSON: " (ex-message e)) {}))))]
            (when-not (map? parsed)
              (throw (ex-info "terminal controller: response is not a JSON object" {})))
            (-> parsed
                (update :status (fn [s] (if (= s "ok") :ok :error)))
                (assoc :ms (- (System/currentTimeMillis) start))))))
      (catch Throwable e
        (error-result (str "terminal controller: " (or (ex-message e) (str e))))))))

(defn- ok-map
  "Normalise a term.py response map to the contract's keyword shape, with
   `:exit-code` (and `:timed-out`, `:status`) filled in when absent."
  [m]
  (let [m (if (map? m) m {})
        exit (or (:exit-code m) (:exitCode m))]
    (cond-> (assoc m :status (if (= :ok (:status m)) :ok :error))
      (some? exit) (assoc :exit-code exit)
      (contains? m :timedOut) (assoc :timed-out (boolean (:timedOut m)))
      (contains? m :packages) (assoc :packages (vec (:packages m)))
      (contains? m :installed) (assoc :installed (vec (:installed m))))))

(defn- drop-dupes
  "Drop redundant aliases term.py returns alongside the hyphenated keys the
   Clojure contract uses, keeping :status/:error/:stdout/:stderr/:cwd."
  [m]
  (dissoc m :exitCode :timedOut))

(defn exec!
  "Run a shell line in the session's container.
   (exec! {:name \"dao-py-…\" :command \"ls\" :cwd \"/work\" :timeout 15})
   -> {:status :ok|:error :stdout s :stderr s :exit-code n :cwd s :timed-out bool :ms n
       :error s}  (never throws)"
  [req]
  (try
    (let [{:keys [name command cwd timeout]} req
          allowed (check-command command)]
      (if-not (:ok allowed)
        ;; allowlist host-side: never reach the controller for a refused command
        {:status :error
         :error (:error allowed)
         :exit-code (or (:exit allowed) 126)
         :stdout "" :stderr ""
         :cwd (or cwd work-root)
         :timed-out false
         :ms 0}
        (-> (controller {:op "exec" :name name :command command
                         :cwd (or cwd work-root)
                         :timeout (or timeout 15)})
            ok-map drop-dupes)))
    (catch Throwable e
      (error-result (str "terminal controller: " (or (ex-message e) (str e)))))))

(defn install!
  "(install! {:name \"dao-py-…\" :packages [\"requests==2.32.3\"]})
   -> {:status :ok|:error :packages [..] :installed [..] :stdout s :error s :exit-code n}"
  [req]
  (try
    (-> (controller (merge {:op "install"} (select-keys req [:name :packages :cpuCores :timeout])))
        ok-map
        (update :packages #(vec (or % [])))
        (update :installed #(vec (or % []))))
    (catch Throwable e
      (error-result (str "terminal controller: " (or (ex-message e) (str e)))
                    :packages [] :installed []))))

(defn stop!
  "docker rm -f <name>, best effort — always returns a map, never throws."
  [name]
  (try
    (-> (controller {:op "stop" :name name})
        ok-map)
    (catch Throwable e
      (error-result (str "terminal controller: " (or (ex-message e) (str e)))))))

(defn available?
  "docker + term.py reachable? -> boolean."
  []
  (try
    (and (some? (io/resource "term.py"))
         (some? (io/file controller-script))
         (let [{:keys [exit out]} (shell/sh "docker" "version" "--format" "{{.Server.Version}}"
                                            :timeout 5000)]
           (and (zero? exit) (not (str/blank? (str/trim (str out)))))))
    (catch Throwable e
      false)))
