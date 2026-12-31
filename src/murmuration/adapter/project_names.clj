(ns murmuration.adapter.project-names
  "Which namespaces are the project's own, by the names of its files: a missing
  one of these was renamed or deleted, and no library has it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.classpath :as classpath]))

(def ^:private shared-roots
  "First segments that say nothing about who owns a namespace."
  #{"com" "org" "net" "io" "clojure"})

(defn- owner
  "The first segment of a namespace name, or the first two when the first one is
  shared by many projects."
  [ns-name]
  (let [segments (str/split (str ns-name) #"\.")]
    (vec (take (if (shared-roots (first segments)) 2 1) segments))))

(defn- namespaces-in
  "The names that the Clojure files below `dir` have by their paths."
  [^java.io.File dir]
  (when (.isDirectory dir)
    (let [top (.toPath dir)]
      (for [^java.io.File f (file-seq dir)
            :when (and (.isFile f) (re-find #"\.cljc?$" (.getName f)))]
        (classpath/path->ns (str/replace (str (.relativize top (.toPath f))) "\\" "/"))))))

(defn own-namespace?
  "A predicate on a namespace name: does it share its first segment (the first
  two behind com, org, net, io or clojure) with one of `names`, or with a file
  in the directories `dirs`, absolute or relative to `root`? The files are looked
  up at the first question."
  [root dirs names]
  (let [owners (delay (set (map owner
                                (concat names
                                        (mapcat #(let [f (io/file %)]
                                                   (namespaces-in (if (.isAbsolute f) f (io/file root %))))
                                                (distinct (map str dirs)))))))]
    (fn [ns-name] (contains? @owners (owner ns-name)))))
