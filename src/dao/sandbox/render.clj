(ns dao.sandbox.render
  "PostGraphics-style frame vocabulary for sandbox output.

  A frame is a plain-data PostGraphics frame program: a vector of ops drawn
  from the `dao.postgraphics` vocabulary (`:frame/clear`, `:draw/fill-rect`,
  `:draw/text`, …). Every op is a map with an `:op/kind`; every color is an
  RGBA vector validated by `dao.postgraphics.validation/valid-color?`, every
  rect is `[x y w h]` with positive w/h (`positive-rect?`), and every number
  in the frame is finite (`finite-number?`). Nothing here touches a renderer
  or a stream: `frame` just builds data, so the result survives `pr-str` /
  `edn/read-string` and can be handed to any postgraphics backend later.

  `frame-lines` is the inverse of `frame` for the text content, and
  `render-text` lowers the same lines to a plain-terminal string. Lines are
  single lines of output: a string containing `\\n` is rejected so that the
  frame <-> lines round-trip is exact.

  Pure lowering only: no I/O, no ambient state, no atoms. The frame is plain
  serializable data (principle 5) so a frame can be logged, stored or carried
  with a continuation unchanged; putting it on a stream is a caller's job."
  (:require [clojure.string :as str]
            [dao.postgraphics.validation :as v]))

(def ^:private style
  "Geometry and palette for a sandbox output frame. Monospace-ish: char width
  is an approximation (0.6 * font-size) used only to size the panel."
  {:background  [0.04 0.04 0.07 1.0]
   :panel       [0.09 0.10 0.16 1.0]
   :foreground  [0.88 0.92 1.0 1.0]
   :font-size   14.0
   :font-family "monospace"
   :char-width  8.4
   :line-height 18.0
   :padding     8.0
   :min-width   96.0})

(defn- check-lines
  "Validate and coerce `lines` to a vector of single-line strings. `nil`
  means no lines. Rejects non-sequential input, non-string elements, and
  strings containing a newline (which would break the inverse)."
  [lines]
  (let [lines (if (nil? lines) [] lines)]
    (when-not (sequential? lines)
      (v/reject! :invalid-lines
                 (str "lines must be a sequential collection of strings, got "
                      (pr-str lines))))
    (doseq [line lines]
      (when-not (string? line)
        (v/reject! :invalid-lines
                   (str "each line must be a string, got " (pr-str line))))
      (when (str/includes? line "\n")
        (v/reject! :invalid-lines
                   (str "a line must not contain a newline: " (pr-str line)))))
    (vec lines)))

(defn- check-finite!
  "Walk `x`; reject any number that is NaN or infinite. Guards the whole
  frame, including fields the op-specific checks do not know about."
  [x]
  (cond
    (number? x)
    (when-not (v/finite-number? x)
      (v/reject! :invalid-frame
                 (str "frame contains a non-finite number: " (pr-str x))))

    (map? x)
    (doseq [[k val] x]
      (check-finite! k)
      (check-finite! val))

    (sequential? x)
    (doseq [val x]
      (check-finite! val))

    :else nil))

(defn- validate-frame!
  "Basic invariant check for a frame program, using
  `dao.postgraphics.validation` predicates. Returns `frame` or throws
  ex-info with `:dao.postgraphics/reason`."
  [frame]
  (when-not (vector? frame)
    (v/reject! :invalid-frame
               (str "frame must be a vector of ops, got " (pr-str frame))))
  (check-finite! frame)
  (doseq [op frame]
    (when-not (map? op)
      (v/reject! :invalid-frame
                 (str "every op must be a map, got " (pr-str op))))
    (let [kind (:op/kind op)]
      (when-not (keyword? kind)
        (v/reject! :invalid-frame (str "op missing :op/kind: " (pr-str op))))
      (v/check-color! op :color)
      (when-let [sw (:stroke-width op)]
        (when-not (and (v/finite-number? sw) (<= 0.0 (double sw)))
          (v/reject! :invalid-frame ":stroke-width must be a finite non-negative number")))
      (case kind
        :frame/clear nil

        (:draw/fill-rect :draw/stroke-rect :draw/image)
        (when-not (v/positive-rect? (:rect op))
          (v/reject! :invalid-frame
                     (str kind " :rect must be [x y w h] with finite w>0, h>0, got "
                          (pr-str (:rect op)))))

        :draw/text
        (do
          (when-not (string? (:text op))
            (v/reject! :invalid-frame
                       (str "draw/text :text must be a string, got "
                            (pr-str (:text op)))))
          (when-not (v/vec2? (:position op))
            (v/reject! :invalid-frame
                       (str "draw/text :position must be [x y] of finite numbers, got "
                            (pr-str (:position op)))))
          (when-let [fs (:font-size op)]
            (when-not (and (v/finite-number? fs) (pos? (double fs)))
              (v/reject! :invalid-frame
                         "draw/text :font-size must be a finite positive number")))
          (when-let [ff (:font-family op)]
            (when-not (string? ff)
              (v/reject! :invalid-frame "draw/text :font-family must be a string")))
          (when-let [al (:align op)]
            (when-not (#{:start :center :end} al)
              (v/reject! :invalid-frame
                         "draw/text :align must be :start, :center or :end")))
          (when-let [l (get-in op [:op/meta :line])]
            (when-not (and (integer? l) (not (neg? l)))
              (v/reject! :invalid-frame
                         "draw/text :op/meta :line must be a non-negative integer"))))

        ;; Unknown kinds are rejected: frame-lines can only invert the
        ;; vocabulary it knows about.
        (v/reject! :invalid-frame
                   (str "unsupported op kind " (pr-str kind))))))
  frame)

(defn- panel-width
  [lines {:keys [char-width min-width padding]}]
  (let [max-chars (reduce max 0 (map count lines))]
    (max (double min-width)
         (+ (* 2.0 (double padding))
            (* max-chars (double char-width))))))

(defn- build-frame
  "Build the frame program for `lines` (already validated) with `style`."
  [lines {:keys [background panel foreground font-size font-family
                 char-width line-height padding]}]
  (let [n (count lines)
        width (panel-width lines {:char-width char-width
                                  :min-width (:min-width style)
                                  :padding padding})
        height (+ (* 2.0 (double padding))
                  (* (double n) (double line-height)))
        text-op
        (fn [i line]
          {:op/kind :draw/text
           :text line
           :position [(double padding)
                      (double (+ padding font-size (* i line-height)))]
           :color foreground
           :font-size (double font-size)
           :font-family font-family
           :align :start
           :op/meta {:line i}})]
    (into [{:op/kind :frame/clear
            :color background}
           {:op/kind :draw/fill-rect
            :rect [0.0 0.0 (double width) (double height)]
            :color panel
            :op/meta {:frame/panel true}}]
          (map-indexed text-op lines))))

(defn frame
  "Build a PostGraphics-style frame program (plain data: a vector of op maps)
  for `lines` of sandbox output.

  The frame is: `:frame/clear` (background), one `:draw/fill-rect` panel
  sized to the longest line and the line count, then one `:draw/text` op per
  line in order, each carrying `:op/meta {:line i}`. All numbers are finite
  doubles, all colors are valid RGBA vectors per
  `dao.postgraphics.validation`, and the panel rect has positive width and
  height. `frame-lines` recovers `lines` from the result.

  `lines` must be a sequential collection of strings without embedded
  newlines; `nil` is treated as no lines. Throws ex-info with
  `:dao.postgraphics/reason` on invalid input."
  [lines]
  (let [lines (check-lines lines)]
    (-> (build-frame lines style)
        validate-frame!)))

(defn frame-lines
  "Inverse of `frame`: return the `[string …]` lines of text carried by a
  frame program, in op order (`:draw/text` ops only; other ops are ignored).

  The frame is validated first (finite numbers, valid colors, positive
  rects, well-formed text ops, supported op kinds); a malformed frame throws
  ex-info with `:dao.postgraphics/reason`."
  [frame]
  (validate-frame!
   frame)
  (->> frame
       (filter #(= :draw/text (:op/kind %)))
       (mapv :text)))

(defn render-text
  "Render `lines` of sandbox output as a plain-terminal string.

  The lines go through the frame program (`frame` then `frame-lines`) so the
  terminal view and the PostGraphics frame carry identical text. Output is
  one line per element, `\\n`-joined and newline-terminated when non-empty;
  no lines renders as `\"\"`."
  [lines]
  (let [lines (frame-lines (frame lines))]
    (if (empty? lines)
      ""
      (str (str/join "\n" lines) "\n"))))
