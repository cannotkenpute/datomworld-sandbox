(ns dao.sandbox.python-test
  (:require [clojure.test :refer [deftest is]]
            [dao.sandbox.service :as svc]))

(deftest validate-limits
  (doseq [opts [{:cpuCores 0} {:cpuCores 5} {:storageMb 512} {:storageMb "16"}]]
    (let [[state result] (svc/op-create (svc/initial-state) opts)]
      (when-let [id (get-in result [:data :id])]
        (svc/op-close state id (get-in result [:data :token])))
      (is (= "error" (:status result))))))

(when (System/getenv "DAO_DOCKER_TEST")
  (deftest python-session
    (let [[s {{:keys [id token]} :data}] (svc/op-create (svc/initial-state) {:cpuCores 2 :storageMb 16})
          current (atom s)
          call (fn [op & args]
                 (let [[s r] (apply op @current id (concat args [token]))]
                   (reset! current s)
                   (:data r)))]
      (try
        (call svc/op-put-file "main.py" "import math, os\nprint(math.sqrt(81))\nprint(open('/sys/fs/cgroup/cpu.max').read().strip())\nprint(os.statvfs('/work').f_blocks * os.statvfs('/work').f_frsize)\nopen('data','w').write('saved')")
        (let [r (call svc/op-run "main.py")]
          (is (= ["9.0" "200000 100000" "16777216"] (:output r)) (pr-str r)))
        (is (= ["saved"] (:output (call svc/op-eval "print(open('data').read())"))))
        (call svc/op-put-file "requirements.txt" "colorama==0.4.6")
        (is (= ["0.4.6"] (:output (call svc/op-eval "import colorama\nprint(colorama.__version__)"))))
        (finally (call svc/op-close))))))
