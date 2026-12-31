(ns dao.sandbox.languages-test
  (:require [clojure.test :refer [deftest is]]
            [dao.sandbox.languages :as lang]))

(deftest python-bindings
  (doseq [[src out val] [["x = 2\nx = x + 1\nx *= 14\nprint(x)\nx" ["42"] 42]
                         ["def inc(x): return x + 1\na = inc(4)\nprint(a)\na * 2" ["5"] 10]
                         ["n = 0\nif n > 1:\n    print('high')\nelif n == 1:\n    print('one')\nelse:\n    print('zero')" ["zero"] nil]
                         ["name = 'a=b' # comment\nprint(name)" ["a=b"] nil]
                         ["def f(x):\n    y = x + 1\n    return y\nprint(f(41))" ["42"] nil]
                         ["x = 5" [] nil]]]
    (is (= {:status :ok :value val :output out} (lang/evaluate "demo.py" src)) src)))
(deftest python-modules
  (let [demo "import tkinter as tk\n\n# Create the main window\nroot = tk.Tk()\n\n# Create a label widget\nlabel = tk.Label(root, text=\"Pong\")\n\n# Pack the label widget to the window\nlabel.pack()\n\n# Start the main event loop\nroot.mainloop()\n\n# Create the main window\nroot = tk.Tk()\n"
        r (lang/evaluate "main.py" demo)]
    (is (= :ok (:status r)) (:error r))
    (is (= ["Pong"] (get-in r [:value :yinWindow :labels]))))
  (is (= {:title "Score" :labels ["42"]}
         (get-in (lang/evaluate "a.py" "from tkinter import Tk, Label\nw = Tk()\nw.title('Score')\nx = Label(w, text=6*7)\nx.pack()\nw.mainloop()") [:value :yinWindow])))
  (is (= ["3.0"] (:output (lang/evaluate "a.py" "import math as m\nprint(m.sqrt(9))"))))
  (is (= :error (:status (lang/evaluate "a.py" "import os")))))
