(ns murmuration.run
  "Run the tests of a Clojure project that a change reaches, and no others.

  In the project's deps.edn, beside its :test alias:
    :murmur {:extra-deps {murmuration/murmuration {:local/root \"...\"}}
             :main-opts [\"-m\" \"murmuration.run\"]}
  then
    clojure -M:test:murmur                what differs from HEAD
    clojure -M:test:murmur --since main   what differs from another revision
    clojure -M:test:murmur --plan         say what would run and why, run nothing

  The revision must be one whose tests passed: what is skipped is skipped
  because it passed there.

  Settings, all optional, in murmuration.edn:
    :aliases  aliases of the test run, [:test] by default
    :aside    files, and directories ending in \"/\", that no test depends on
              unless its code reads files. Such a test is always selected."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]
            [murmuration.adapter.classpath :as classpath]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util StringTokenizer)))

(defn- read-edn [root file]
  (let [f (io/file root file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn settings
  "Where the source and the tests of the project in `root` are."
  [root]
  (let [{:keys [aliases aside]} (read-edn root "murmuration.edn")
        aliases (or aliases [:test])
        deps (read-edn root "deps.edn")]
    {:aliases aliases
     :aside (or aside [])
     :paths (vec (filter string? (or (:paths deps) ["src"])))
     :test-paths (vec (distinct (filter string? (mapcat #(get-in deps [:aliases % :extra-paths])
                                                        aliases))))}))

(defn- below? [path dir] (str/starts-with? path (str dir "/")))

(defn- aside-fn [root since {:keys [aside aliases]}]
  (fn [path]
    (boolean
     (or (some #(if (str/ends-with? % "/") (str/starts-with? path %) (= path %)) aside)
         (and (= "deps.edn" path)
              (try (clj/same-basis? (git/git root "show" (str since ":./deps.edn"))
                                    (slurp (io/file root "deps.edn"))
                                    aliases)
                   (catch Exception _ false)))))))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "murmuration" (make-array FileAttribute 0))))

(defn- delete-tree [dir]
  (doseq [f (reverse (file-seq dir))] (io/delete-file f true)))

(defn plan
  "What the difference between `since` and the working tree in `root` selects.
    :classpath  entries of the test run; its dependencies that call back into
                the project are read from there
  Returns {:run [{:ns symbol :why [ids]}] :skip [symbols] :all? reason-or-nil
  :because [paths] :changed [paths]}."
  [{:keys [root since classpath]}]
  (let [{:keys [paths test-paths] :as settings} (settings root)
        dir (temp-dir)]
    (try
      (let [here (.getCanonicalPath (io/file root))
            entries (remove #(or (= % here) (below? % here))
                            (map #(.getCanonicalPath (io/file %)) classpath))
            dirs (concat paths test-paths)
            modules (set (map classpath/path->ns
                              (keys (classpath/sources (map #(io/file root %) dirs)))))
            outside (classpath/export! (classpath/callbacks (classpath/sources entries) modules)
                                       (doto (io/file dir "outside") .mkdirs))
            graph-of #(clj/analyze {:root % :paths paths :test-paths test-paths :outside outside})
            old-root (io/file dir "old")
            _ (git/export! root since old-root)
            _ (doseq [d dirs] (.mkdirs (io/file old-root d)))
            graphs [(graph-of old-root) (graph-of root)]
            changed (git/changed-paths root since)
            {:keys [change unknown]}
            (git/->change {:old (first graphs) :new (second graphs) :paths changed
                           :analysed? (fn [p] (and (clj/source-file? p) (some #(below? p %) dirs)))
                           :aside? (aside-fn root since settings)})
            {:keys [value witness]} (graph/select graphs change (edges/test-ids (second graphs)))
            ns-of (into {} (map (juxt :id (comp symbol :module))) (:subjects (second graphs)))]
        {:run (vec (for [id (sort (:selected value))]
                     {:ns (ns-of id) :why (graph/why graphs change id)}))
         :skip (mapv ns-of (sort (:skipped value)))
         :all? (when (:affects-all? witness) (:reason witness))
         :because (vec (concat unknown (mapcat :unresolved graphs)))
         :changed changed})
      (finally (delete-tree dir)))))

(defn- explain [{:keys [run skip all? because changed]}]
  (println (count changed) "changed files," (count run) "test namespaces to run,"
           (count skip) "skipped")
  (when all? (println "everything runs:" all? (str/join ", " (distinct because))))
  (doseq [{:keys [ns why]} run]
    (println " " ns (if (or all? (nil? why)) "" (str "  <- " (str/join " <- " (rest why)))))))

(defn- options [args]
  (loop [[a & more] args acc {:since "HEAD"}]
    (case a
      nil acc
      "--plan" (recur more (assoc acc :plan? true))
      "--since" (recur (rest more) (assoc acc :since (or (first more) "HEAD")))
      (throw (ex-info (str "unknown argument " a ". Known: --since REVISION, --plan") {})))))

(defn -main [& args]
  (let [{:keys [since plan?]} (options args)
        entries (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path")
                                                   java.io.File/pathSeparator))
        found (plan {:root "." :since since :classpath entries})
        names (map :ns (:run found))]
    (explain found)
    (let [failed? (when (and (seq names) (not plan?))
                    (apply require names)
                    (not (test/successful? (apply test/run-tests names))))]
      (shutdown-agents)
      (System/exit (if failed? 1 0)))))
