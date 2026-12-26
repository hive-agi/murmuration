(ns murmuration.adapter.classpath
  "Dependencies that call back into the project: a library whose macro expands to
  a call of the project's code, or that requires one of its namespaces. Without
  their source the graph has no path through them.

  A file calls back when its text names a namespace of the project, or one of
  another file that calls back. Only the text is read, nothing is loaded."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.util StringTokenizer)
           (java.util.zip ZipFile)))

(def ^:private delimiters " \t\r\n,;()[]{}\"'`~@^#/\\")

(defn names-in
  "The words of a source text that may be namespace names."
  [text]
  (set (enumeration-seq (StringTokenizer. text delimiters))))

(defn path->ns
  "The namespace that a file at `path` below a classpath root defines."
  [path]
  (-> (subs path 0 (str/last-index-of path "."))
      (str/replace "/" ".")
      (str/replace "_" "-")))

(defn callbacks
  "The part of `sources`, a map of path to text, that reaches one of `modules`,
  a set of namespace names. A file that is itself one of them is left out."
  [sources modules]
  (let [outside (into {} (for [[path text] sources
                               :let [n (path->ns path)]
                               :when (not (contains? modules n))]
                           [path {:ns n :names (names-in text)}]))]
    (loop [reached modules, found #{}]
      (let [new (for [[path {:keys [names]}] outside
                      :when (and (not (found path)) (some reached names))]
                  path)]
        (if (seq new)
          (recur (into reached (map (comp :ns outside)) new) (into found new))
          (select-keys sources found))))))

(defn- source? [path]
  (and (or (str/ends-with? path ".clj") (str/ends-with? path ".cljc"))
       (not (str/includes? path "clj-kondo"))
       (not (str/starts-with? path "META-INF"))))

(defn- jar-sources [file]
  (with-open [zip (ZipFile. (io/file file))]
    (into {} (for [^java.util.zip.ZipEntry e (enumeration-seq (.entries zip))
                   :when (source? (.getName e))]
               [(.getName e) (slurp (.getInputStream zip e))]))))

(defn- dir-sources [dir]
  (let [root (.toPath (io/file dir))]
    (into {} (for [^java.io.File f (file-seq (io/file dir))
                   :let [path (str (.relativize root (.toPath f)))]
                   :when (and (.isFile f) (source? path))]
               [path (slurp f)]))))

(defn sources
  "path -> text of the Clojure files in the classpath `entries`, first one wins."
  [entries]
  (reduce (fn [acc entry]
            (let [f (io/file entry)]
              (cond (.isDirectory f) (merge (dir-sources f) acc)
                    (.isFile f) (merge (jar-sources f) acc)
                    :else acc)))
          {} entries))

(defn export!
  "Write a map of path to text below `dir`. Returns `dir`."
  [files dir]
  (doseq [[path text] files
          :let [f (io/file dir path)]]
    (io/make-parents f)
    (spit f text))
  dir)
