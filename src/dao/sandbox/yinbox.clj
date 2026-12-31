(ns dao.sandbox.yinbox
  "yin.box python3:core — the non-Docker, Yin.VM execution path (DaoCompute seam).

  Runs the supported Python subset directly through Yin.VM (no Docker, no
  CPython). Exposes the runtime identity (image, engine, semantic ABI,
  compatibility matrix) and an eval path, distinct from the CPython
  compatibility backend dao.sandbox.python.

  Honesty: python3:core realises only the verified Yang subset. Assignments,
  loops, imports and mutable collections are NOT yet supported; an unsupported
  program is reported as such, never silently run elsewhere."
  (:require [yin.box.runtime.python3.adapter :as adapter]
            [yin.box.runtime.python3.compiler :as compiler]
            [yin.box.runtime.python3.compatibility :as compat]
            [yin.box.runtime.python3.image :as image]))

(def runtime-id "python3:core")

(def manifest
  (delay (let [m (image/read-image)]
           (when-not (= m image/core-image)
             (throw (ex-info "python.box does not match the installed provider" {})))
           m)))

(defn selected? []
  (= "python.box" (System/getenv "DAO_SANDBOX_RUNTIME")))

(defn runtime-identity
  "The yin.box python3:core runtime identity — pure data, safe to serialize."
  []
  {:runtime "python3:core"
   :engine "yin.vm"
   :semantic-abi "yin-python3-v1"
   :image-version (:image/version @manifest)
   :image-file "python.box"
   :compatibility (into (sorted-map)
                        (map (fn [[k v]] [(name k) (select-keys v [:status :target])])
                             compat/matrix))})

(defn supported?
  "True when `source` stays within the runnable subset (no unsupported feature)."
  [source]
  (nil? (compiler/detect-unsupported (str source))))

(defn- sanitize-value
  "Never leak a raw VM value (a closure carries its :datoms)."
  [v]
  (cond
    (or (nil? v) (number? v) (string? v) (boolean? v)) v
    (fn? v) {:type "closure"}
    (map? v) {:type "record"}
    :else (pr-str v)))

(defn eval-source
  "Compile + evaluate Python source through yin.box python3:core.

  Returns {:status \"ok\"|\"error\" :value ... :output [..] :ms n :error ...}."
  [source]
  (let [src (str source)]
    (if-let [f (compiler/detect-unsupported src)]
      {:status "error"
       :value nil
       :output []
       :ms 0
       :error (str "unsupported Python feature: " (name f)
                   " (python3:core realises the verified Yang subset only)")}
      (let [ctx (adapter/create-context! adapter/yin-provider @manifest {})
            res (try (adapter/evaluate! adapter/yin-provider ctx src nil)
                     (finally (adapter/destroy! adapter/yin-provider ctx)))]
        {:status (name (:status res))
         :value (sanitize-value (:value res))
         :output (vec (or (:output res) []))
         :ms (:ms res)
         :error (:error res)}))))
