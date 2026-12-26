(ns dao.sandbox.render-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dao.postgraphics.validation :as v]
            [dao.sandbox.render :as render]))

(defn- rejection-reason
  "Run thunk, expect an ex-info rejection carrying :dao.postgraphics/reason."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:dao.postgraphics/reason (ex-data e)))))

(defn- plain-data?
  "True when x is built only from vectors, maps, strings, keywords, finite
  numbers (longs/doubles) and booleans — i.e. it survives pr-str / edn."
  [x]
  (cond
    (or (string? x) (keyword? x) (boolean? x) (nil? x)) true
    (integer? x) true
    (double? x) (and (not (Double/isNaN x)) (not (Double/isInfinite x)))
    (vector? x) (every? plain-data? x)
    (map? x) (every? (fn [[k val]] (and (plain-data? k) (plain-data? val))) x)
    :else false))

(defn- text-ops [frame]
  (filterv #(= :draw/text (:op/kind %)) frame))

;; ---------------------------------------------------------------------------
;; frame shape and vocabulary
;; ---------------------------------------------------------------------------

(deftest frame-shape
  (let [lines ["print(42)" "42"]
        f (render/frame lines)]
    (is (vector? f) "frame is a plain vector of op maps")
    (is (every? map? f))
    (is (= :frame/clear (:op/kind (first f))) "first op clears the background")
    (let [panel (second f)
          texts (text-ops f)]
      (is (= :draw/fill-rect (:op/kind panel)))
      (testing "panel rect is valid and derived from the lines"
        (is (v/positive-rect? (:rect panel)))
        (is (= 0.0 (nth (:rect panel) 0)))
        (is (= 0.0 (nth (:rect panel) 1)))
        (is (>= (nth (:rect panel) 2) (* (count "print(42)") 8.4))
            "panel is at least as wide as the longest line's characters")
        (is (> (nth (:rect panel) 3) 0.0)))
      (testing "one draw/text op per line, in order"
        (is (= lines (mapv :text texts)))
        (is (= (range (count lines)) (mapv #(get-in % [:op/meta :line]) texts)))
        (is (every? string? (map :text texts)))))))

(deftest frame-ops-use-valid-postgraphics-vocabulary
  (let [f (render/frame ["a" "bb" "ccc"])]
    (doseq [op f]
      (is (keyword? (:op/kind op)))
      (is (contains? #{:frame/clear :draw/fill-rect :draw/text} (:op/kind op)))
      (when (contains? op :color)
        (is (v/valid-color? (:color op))))
      (when (contains? op :rect)
        (is (v/positive-rect? (:rect op))))
      (when (= :draw/text (:op/kind op))
        (is (v/vec2? (:position op)))
        (is (and (v/finite-number? (:font-size op))
                 (pos? (:font-size op))))))
    (testing "all numbers in the frame are finite"
      (letfn [(numbers [x]
                (cond (number? x) [x]
                      (map? x) (mapcat (fn [[k val]] (concat (numbers k) (numbers val))) x)
                      (sequential? x) (mapcat numbers x)
                      :else nil))]
        (is (every? v/finite-number? (numbers f)))))))

(deftest frame-geometry-tracks-line-count
  (let [one (render/frame ["x"])
        three (render/frame ["x" "y" "z"])
        panel-one (second one)
        panel-three (second three)
        ys (mapv #(nth (:position %) 1) (text-ops three))
        big (render/frame [(apply str (repeat 200 "x"))])]
    (is (< (nth (:rect panel-one) 3) (nth (:rect panel-three) 3))
        "panel grows taller with more lines")
    (is (= (- (nth ys 1) (nth ys 0)) (- (nth ys 2) (nth ys 1)))
        "text baselines advance by a constant line height")
    (is (= 18.0 (- (nth ys 1) (nth ys 0))))
    (is (apply < ys) "lines are laid out top to bottom")
    (is (> (nth (:rect (second big)) 2) (nth (:rect panel-one) 2))
        "panel grows wider for a longer line")
    (is (v/positive-rect? (:rect (second big))))))

(deftest empty-frame
  (let [f (render/frame [])]
    (is (vector? f))
    (is (= [:frame/clear :draw/fill-rect] (mapv :op/kind f)))
    (is (v/positive-rect? (:rect (second f))) "even an empty frame has a positive rect")
    (is (= [] (render/frame-lines f))))
  (testing "nil lines are treated as no lines"
    (is (= (render/frame []) (render/frame nil)))))

;; ---------------------------------------------------------------------------
;; round-trip: frame <-> lines
;; ---------------------------------------------------------------------------

(deftest frame-lines-round-trip
  (doseq [lines [[] [""] ["single"] ["line one" "line two" "line three"]
                 ["a" "" "c"] ["" "" ""] ["with\ttab" "trailing   " "  leading"]
                 ["unicode: λ → ∞" "emoji-ish: :)"] (mapv str (range 200))]]
    (testing (str "round-trip of " (count lines) " lines")
      (is (= lines (render/frame-lines (render/frame lines)))))))

(deftest frame-is-plain-data-and-survives-printing
  (let [lines ["print(42)" "hello" "" "world"]
        f (render/frame lines)]
    (is (plain-data? f) "vector/map/string/keyword/number/boolean only")
    (is (= f (edn/read-string (pr-str f)))
        "edn/read-string of pr-str reconstructs the identical frame")
    (is (= f (edn/read-string (binding [*print-length* nil *print-level* nil]
                                (pr-str f)))))
    (is (= lines (render/frame-lines (edn/read-string (pr-str f))))
        "the frame recovered from EDN still inverts to the original lines")
    (is (= lines (render/frame-lines (read-string (pr-str f))))
        "plain read-string also reconstructs it")
    (testing "frame is deterministic"
      (is (= f (render/frame lines))))))

(defn- with-text-op
  "Copy of a valid frame with the first :draw/text op replaced by (f op)."
  [frame f]
  (let [replaced? (atom false)]
    (mapv (fn [op]
            (if (and (= :draw/text (:op/kind op)) (not @replaced?))
              (do (reset! replaced? true) (f op))
              op))
          frame)))

(deftest frame-lines-inverts-other-ops-and-order
  (testing "non-text ops are ignored by the inverse"
    (let [f (render/frame ["a" "b"])
          extra (into [{:op/kind :draw/fill-rect
                        :rect [0.0 0.0 10.0 10.0]
                        :color [0.1 0.2 0.3 1.0]}] f)]
      (is (= ["a" "b"] (render/frame-lines extra)))))
  (testing "frame-lines follows op order"
    (let [f (render/frame ["first" "second"])
          reordered (vec (reverse (text-ops f)))
          prefix (filterv #(not= :draw/text (:op/kind %)) f)]
      (is (= ["second" "first"] (render/frame-lines (into (vec prefix) reordered)))))))

(deftest frame-lines-accepts-a-hand-built-minimal-frame
  (let [f [{:op/kind :draw/text
            :text "hi"
            :position [0.0 0.0]
            :color [1.0 1.0 1.0 1.0]}]]
    (is (= ["hi"] (render/frame-lines f)))))

;; ---------------------------------------------------------------------------
;; input validation
;; ---------------------------------------------------------------------------

(deftest frame-rejects-bad-lines
  (is (= :invalid-lines (rejection-reason #(render/frame "not a collection"))))
  (is (= :invalid-lines (rejection-reason #(render/frame 42))))
  (is (= :invalid-lines (rejection-reason #(render/frame [:ok 7]))))
  (is (= :invalid-lines (rejection-reason #(render/frame [nil]))))
  (is (= :invalid-lines (rejection-reason #(render/frame ["ok" :kw]))))
  (is (= :invalid-lines (rejection-reason #(render/frame ["ok" ["nested"]]))))
  (is (= :invalid-lines (rejection-reason #(render/frame ["two\nlines"])))
      "embedded newline breaks the inverse and is rejected")
  (is (= :invalid-lines (rejection-reason #(render/frame ["trailing\n"]))))
  (is (nil? (rejection-reason #(render/frame (list "a" "b"))))
      "a list of strings is accepted")
  (is (= ["a" "b"] (render/frame-lines (render/frame (list "a" "b"))))))

(deftest frame-rejects-non-finite-and-bad-op-values
  (let [valid (render/frame ["ok"])
        bad-pos (with-text-op valid #(assoc % :position [Double/NaN 1.0]))
        inf-font (with-text-op valid #(assoc % :font-size Double/POSITIVE_INFINITY))
        neg-font (with-text-op valid #(assoc % :font-size -1.0))
        zero-font (with-text-op valid #(assoc % :font-size 0.0))
        bad-color (with-text-op valid #(assoc % :color [2.0 0.0 0.0 1.0]))
        bad-color-arity (with-text-op valid #(assoc % :color [0.0 0.0 1.0]))
        bad-position (with-text-op valid #(assoc % :position [1.0]))
        bad-text (with-text-op valid #(assoc % :text 42))
        bad-line-meta (with-text-op valid #(assoc % :op/meta {:line -3}))
        bad-family (with-text-op valid #(assoc % :font-family :mono))
        bad-align (with-text-op valid #(assoc % :align :middle))
        no-kind (with-text-op valid #(dissoc % :op/kind))
        unknown-kind (with-text-op valid #(assoc % :op/kind :draw/quadratic))
        bad-rect (mapv #(if (= :draw/fill-rect (:op/kind %))
                          (assoc % :rect [0.0 0.0 0.0 10.0])
                          %)
                       valid)
        inf-rect (mapv #(if (= :draw/fill-rect (:op/kind %))
                          (assoc % :rect [0.0 0.0 Double/POSITIVE_INFINITY 1.0])
                          %)
                       valid)]
    (is (render/frame-lines valid) "control: the untouched frame validates")
    (testing "invalid colors reject via the shared postgraphics check-color!"
      (doseq [[label f] [["out-of-range color" bad-color]
                         ["3-channel color" bad-color-arity]]]
        (testing label
          (is (= :validation-failure (rejection-reason #(render/frame-lines f)))))))
    (doseq [[label f] [["NaN position" bad-pos]
                       ["infinite font-size" inf-font]
                       ["negative font-size" neg-font]
                       ["zero font-size" zero-font]
                       ["short position" bad-position]
                       ["non-string text" bad-text]
                       ["negative :op/meta :line" bad-line-meta]
                       ["non-string font-family" bad-family]
                       ["bad align" bad-align]
                       ["missing :op/kind" no-kind]
                       ["unknown op kind" unknown-kind]
                       ["zero-width rect" bad-rect]
                       ["infinite rect" inf-rect]]]
      (testing label
        (is (= :invalid-frame (rejection-reason #(render/frame-lines f))))))))

(deftest frame-lines-rejects-malformed-frame-structure
  (is (= :invalid-frame (rejection-reason #(render/frame-lines nil))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines "frame"))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines {:op/kind :frame/clear}))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines (list {:op/kind :frame/clear}))))
      "a list is not a frame program; frames are vectors")
  (is (= :invalid-frame (rejection-reason #(render/frame-lines [:not-a-map]))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines [{}]))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines [{:op/kind :draw/text}]))))
  (is (= :invalid-frame (rejection-reason #(render/frame-lines
                                             [{:op/kind :frame/clear
                                               :color [0.0 0.0 0.0 Double/NaN]}])))
      "NaN hidden in a color vector is caught by the finite walk")
  (is (= :invalid-frame (rejection-reason #(render/frame-lines
                                             [{:op/kind :draw/text
                                               :text "x"
                                               :position [0.0 0.0]
                                               :color [1.0 1.0 1.0 1.0]
                                               :op/meta {:line "zero"}}])))))

(deftest rejection-is-ex-info-with-reason-and-message
  (try
    (render/frame ["two\nlines"])
    (is false "should have thrown")
    (catch clojure.lang.ExceptionInfo e
      (is (= :invalid-lines (:dao.postgraphics/reason (ex-data e))))
      (is (str/includes? (ex-message e) "invalid-lines")))))

;; ---------------------------------------------------------------------------
;; render-text
;; ---------------------------------------------------------------------------

(deftest render-text-output
  (is (= "" (render/render-text [])))
  (is (= "" (render/render-text nil)))
  (is (= "print(42)\n" (render/render-text ["print(42)"])))
  (is (= "a\nb\nc\n" (render/render-text ["a" "b" "c"])))
  (is (= "a\n\nb\n" (render/render-text ["a" "" "b"])) "blank lines are preserved")
  (is (= "\n" (render/render-text [""])) "a lone blank line is still a line")
  (is (= "  indented\n" (render/render-text ["  indented"])))
  (testing "no carriage returns and single trailing newline"
    (let [s (render/render-text ["x" "y"])]
      (is (not (str/includes? s "\r")))
      (is (str/ends-with? s "\n"))
      (is (not (str/ends-with? s "\n\n"))))
    (is (= "\n\n" (render/render-text ["" ""]))
        "two blank lines render as two newlines (one per line)"))
  (testing "newline-separated lines recover the input exactly"
    (doseq [lines [["one"] ["one" "two"] ["a" "" "c"] [""] ["x" "  y  " "z"]]]
      (let [s (render/render-text lines)
            parts (str/split s #"\n" -1)]
        (is (= (conj (vec lines) "") parts)
            "split on \\n gives the lines plus the terminating empty string")))))

(deftest render-text-agrees-with-frame
  (doseq [lines [[] ["print(42)"] ["a" "b" "c"] ["a" "" "b"] (mapv str (range 50))]]
    (let [from-frame (render/frame-lines (render/frame lines))
          from-text (if (empty? lines)
                      []
                      (butlast (str/split (render/render-text lines) #"\n" -1)))]
      (is (= from-frame from-text)
          "terminal text and PostGraphics frame carry identical lines"))))

(deftest render-text-validates-lines-like-frame
  (is (= :invalid-lines (rejection-reason #(render/render-text "not lines"))))
  (is (= :invalid-lines (rejection-reason #(render/render-text ["ok" 1]))))
  (is (= :invalid-lines (rejection-reason #(render/render-text ["a\nb"])))))

;; ---------------------------------------------------------------------------
;; multi-line output from a realistic sandbox run
;; ---------------------------------------------------------------------------

(deftest multi-line-sandbox-output-frame
  (let [output ["hello from yin" "42" "7" "" "done"]
        f (render/frame output)
        texts (text-ops f)
        panel (second f)]
    (is (= 5 (count texts)))
    (is (= output (mapv :text texts)))
    (is (= output (render/frame-lines f)))
    (is (= "hello from yin\n42\n7\n\ndone\n" (render/render-text output)))
    (testing "every text baseline sits inside the panel rect"
      (let [[x y w h] (:rect panel)]
        (doseq [op texts]
          (let [[tx ty] (:position op)]
            (is (>= tx x))
            (is (> ty y))
            (is (< ty (+ y h)))
            (is (< tx (+ x w)))))))
    (testing "the longest line drives the width"
      (is (= (+ (* 2.0 8.0) (* (count "hello from yin") 8.4))
             (nth (:rect panel) 2))))))
