(ns dao.sandbox.term-test
  "Unit tests for dao.sandbox.term: allowlist, parser, cwd rules, controller call.
   No Docker needed — every test here runs offline."
  (:require [clojure.test :refer [deftest is testing]]
            [dao.sandbox.term :as term]))

(deftest allowlist-table
  (testing "every §1 command is accepted as a bare word"
    (doseq [c ["ls" "cat" "cp" "mv" "rm" "mkdir" "rmdir" "touch" "echo" "head"
               "tail" "wc" "grep" "sed" "awk" "sort" "uniq" "cut" "tr" "find"
               "pwd" "cd" "env" "date" "which" "python" "python3" "pip" "pip3"
               "sh" "bash" "true" "false" "test" "printf" "tee" "xargs"
               "chmod" "chown" "ln" "readlink" "realpath" "stat" "file" "diff"
               "tar" "gzip" "gunzip" "unzip" "curl" "wget" "git" "node" "npm"
               "make" "uname" "whoami" "id" "export"]]
      (let [r (term/check-command c)]
        (is (true? (:ok r)) (str c " -> " (pr-str r))))))

(deftest reject-not-allowed
  (testing "a command outside the list is refused with the contract shape"
    (doseq [c ["vim x" "nano file" "ssh host" "docker ps" "nc -l 80" "kill 1"]]
      (let [r (term/check-command c)]
        (is (false? (:ok r)) c)
        (is (re-find #"^command not allowed: " (:error r)) (pr-str r))
        (is (= 126 (:exit r)) c))))
  (testing "the refused name is reported verbatim"
    (is (= "command not allowed: vim" (:error (term/check-command "vim x"))))
    (is (= "command not allowed: python2" (:error (term/check-command "/usr/bin/python2 -c 1")))))
  (testing "a later segment is checked too"
    (is (false? (:ok (term/check-command "ls && vim x"))))
    (is (false? (:ok (term/check-command "ls | grep x | nano y"))))
    (is (false? (:ok (term/check-command "ls ; nc -l 80"))))
    (is (false? (:ok (term/check-command "ls || ssh host"))))))

(deftest parser-shapes
  (testing "one simple command"
    (is (= [{:head "ls" :args ["-la"]}]
           (term/parse-segments "ls -la")))
    (is (= [{:head "ls" :args []}]
           (term/parse-segments "  ls  "))))
  (testing "&& || ; | split into segments"
    (is (= [{:head "ls" :args []} {:head "cat" :args ["a"]}]
           (term/parse-segments "ls && cat a")))
    (is (= [{:head "ls" :args []} {:head "cat" :args ["a"]}]
           (term/parse-segments "ls||cat a")))
    (is (= [{:head "echo" :args ["hi"]} {:head "wc" :args ["-l"]}]
           (term/parse-segments "echo hi ; wc -l")))
    (is (= [{:head "ls" :args []} {:head "grep" :args ["x"]}]
           (term/parse-segments "ls | grep x")))
    (is (= 3 (count (term/parse-segments "a&&b||c;d|e"))) "compressed operators split too"))
  (testing "operators inside quotes do not split"
    (is (= [{:head "echo" :args ["a && b"]}]
           (term/parse-segments "echo \"a && b\"")))
    (is (= [{:head "echo" :args ["a; b|c"]}]
           (term/parse-segments "echo 'a; b|c'")))
    (is (= [{:head "printf" :args ["%s" "x>y"]}]
           (term/parse-segments "printf \"%s\" 'x>y'"))))
  (testing "leading VAR=value assignments are stripped from the head"
    (is (= [{:head "ls" :args ["-la"]}]
           (term/parse-segments "FOO=1 ls -la")))
    (is (= [{:head "ls" :args []}]
           (term/parse-segments "A=1 B=\"two words\" ls")))
    (is (true? (:ok (term/check-command "FOO=1 ls"))))
    (is (false? (:ok (term/check-command "FOO=1 vim x"))))
    (is (= "command not allowed: vim" (:error (term/check-command "FOO=1 vim x")))))
  (testing "a bare assignment is not a command"
    (is (thrown? clojure.lang.ExceptionInfo (term/parse-segments "FOO=1")))
    (is (false? (:ok (term/check-command "FOO=1")))))
  (testing "redirections are not the command head"
    (is (= [{:head "echo" :args ["hi" ">" "out.txt"]}]
           (term/parse-segments "echo hi > out.txt")))
    (is (true? (:ok (term/check-command "echo hi > /work/out.txt"))))
    (is (true? (:ok (term/check-command "cat < /work/a"))))
    (is (false? (:ok (term/check-command "> /work/out.txt vim x"))))))
  (testing "paths to an allowed binary are allowed by basename"
    (is (true? (:ok (term/check-command "/bin/ls -la"))))
    (is (= "/bin/ls" (:head (first (term/parse-segments "/bin/ls -la")))))))

(deftest parser-bad-commands
  (doseq [bad ["" "   " "ls && " "&& ls" "ls |" "echo 'unterminated" "echo \"nope" "ls | | wc"]]
    (is (thrown? clojure.lang.ExceptionInfo (term/parse-segments bad)) (pr-str bad)))
  (testing "the exception carries :code :bad-command"
    (try (term/parse-segments "&& ls")
         (catch clojure.lang.ExceptionInfo e
           (is (= :bad-command (:code (ex-data e)))))))
  (testing "check-command turns a parse failure into a refusal, never a throw"
    (is (false? (:ok (term/check-command "echo 'unterminated"))))
    (is (false? (:ok (term/check-command nil))))
    (is (integer? (:exit (term/check-command "&& ls"))))))

(deftest cwd-rules
  (testing "relative paths stay under /work"
    (is (= {:ok true :cwd "/work/x"} (term/normalise-cwd "/work" "x")))
    (is (= {:ok true :cwd "/work/a/b"} (term/normalise-cwd "/work" "a/b")))
    (is (= {:ok true :cwd "/work/b"} (term/normalise-cwd "/work/a" "../b")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "."))))
  (testing "cd .. at the root stays at /work"
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "..")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "../.."))))
  (testing "absolute paths under /work"
    (is (= {:ok true :cwd "/work/tmp"} (term/normalise-cwd "/work" "/work/tmp")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "/work")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "/work/.."))))
  (testing "~ means /work"
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work/a/b" "~")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "~")))
    (is (= {:ok true :cwd "/work"} (term/normalise-cwd "/work" "~/")))
    (is (= {:ok true :cwd "/work/src"} (term/normalise-cwd "/work" "~/src"))))
  (testing "escapes and bad input are refused"
    (is (= {:ok false :error "path escapes /work"} (term/normalise-cwd "/work" "/etc")))
    (is (= {:ok false :error "path escapes /work"} (term/normalise-cwd "/work" "/etc/passwd")))
    (is (= {:ok false :error "path escapes /work"} (term/normalise-cwd "/work" "../etc")))
    (is (= {:ok false :error "path escapes /work"} (term/normalise-cwd "/work/a" "../../etc")))
    (is (= {:ok false :error "path escapes /work"} (term/normalise-cwd "/work" "/work/../../etc")))
    (is (false? (:ok (term/normalise-cwd "/work" "/work/../etc"))))
    (is (false? (:ok (term/normalise-cwd "/work" "a\u0000b"))))
    (is (false? (:ok (term/normalise-cwd "/work" (str "/work/" (apply str (repeat 600 "a")))))))
    (is (false? (:ok (term/normalise-cwd "/work" ""))))
    (is (false? (:ok (term/normalise-cwd "/work" nil))))))

(deftest available-is-boolean
  (is (boolean? (term/available?))))

(deftest exec-never-throws
  (testing "allowlist refusal is returned without touching the controller"
    (let [r (term/exec! {:name "dao-py-00000000-0000-0000-0000-000000000000" :command "vim x"})]
      (is (= :error (:status r)))
      (is (= "command not allowed: vim" (:error r)))
      (is (= 126 (:exit-code r)))
      (is (false? (:timed-out r)))))
  (testing "a garbage request comes back as a structured error, never an exception"
    (doseq [req [{} {:command "ls"} {:name "dao-py-00000000-0000-0000-0000-000000000000"}
                 {:name "bad name" :command "ls"} nil]]
      (let [r (term/exec! req)]
        (is (map? r) (pr-str req))
        (is (#{:ok :error} (:status r)) (pr-str r))))))

(deftest install-never-throws
  (doseq [req [{} nil {:name "dao-py-00000000-0000-0000-0000-000000000000" :packages []}
               {:name "dao-py-00000000-0000-0000-0000-000000000000" :packages ["requests==2.32.3"]}]]
    (let [r (term/install! req)]
      (is (map? r) (pr-str req))
      (is (#{:ok :error} (:status r)) (pr-str r))
      (is (vector? (:packages r)) (pr-str r))
      (is (vector? (:installed r)) (pr-str r)))))

(when (System/getenv "DAO_DOCKER_TEST")
  (deftest exec-docker
    (let [name (System/getenv "DAO_DOCKER_TEST_NAME")]
      (when name
        (let [r (term/exec! {:name name :command "ls /work" :cwd "/work" :timeout 15})]
          (is (= :ok (:status r)) (pr-str r))
          (is (= 0 (:exit-code r)) (pr-str r)))))))
