(ns dao.sandbox.completion-test
  (:require [clojure.test :refer [deftest is]]))

(deftest fill-middle
  (let [lookup #(try (requiring-resolve %) (catch Exception _ nil))
        payload (lookup 'dao.sandbox.completion/payload)
        clean (lookup 'dao.sandbox.completion/clean)]
    (is (some? payload))
    (is (some? clean))
    (when (and payload clean)
      (let [req (payload "print(" ")")]
        (is (= "<|fim_prefix|>print(<|fim_suffix|>)<|fim_middle|>" (:prompt req)))
        (is (:raw req))
        (is (false? (:stream req))))
      (is (= " x + y" (clean " x + y\nnext" "")))
      (is (= "42" (clean "42)" ")")))
      (is (= "" (clean "```python" "")))
      (is (= "" (clean "<|endoftext|>" ""))))))
