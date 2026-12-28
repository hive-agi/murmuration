(ns murmuration.adapter.clojure-project
  "The Clojure project adapter: what murmuration.run needs to know about a
  project whose build is deps.edn and whose tests run with clojure.test.

  `adapter` is the map of functions murmuration.run calls:
    :settings   the deps.edn part of the settings, with the :aside of
                murmuration.edn
    :dirs       the directories the graph covers, relative to root
    :prepare    the classpath dependencies that call back into the project,
                exported once under a temporary directory
    :analyze    clj-kondo's graph of one checkout
    :source?    a source file of the graph
    :unchanged? a changed deps.edn that says the same as the committed one
    :test-name  the namespace symbol of a test subject
    :run-tests  require and run the test namespaces with clojure.test"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]
            [murmuration.adapter.classpath :as classpath]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.git :as git]
            [murmuration.adapter.load-error :as load-error]
            [murmuration.outcome :as outcome]))

(defn- file-edn
  "The EDN content of `file` under `root`, or nil when there is none.
  (murmuration is a library with no hive-di dependency, so it reads its own.)"
  [root file]
  (let [f (io/file root file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn- below? [path dir] (str/starts-with? path (str dir "/")))

(defn- settings
  "Where the source and the tests of the Clojure project in `root` are. `edn`
  is the content of murmuration.edn, or nil when there is none."
  [root edn]
  (let [{:keys [aliases aside]} edn
        aliases (or aliases [:test])
        deps (file-edn root "deps.edn")]
    {:aliases aliases
     :aside (or aside [])
     :paths (vec (filter string? (or (:paths deps) ["src"])))
     :test-paths (vec (distinct (filter string? (mapcat #(get-in deps [:aliases % :extra-paths])
                                                        aliases))))}))

(defn- dirs [{:keys [paths test-paths]}] (concat paths test-paths))

(defn- ignored-input?
  "Is `path`, a file that git ignores, in a directory of the classpath? Source,
  helper or resource, it counts. When the project's own directory is one, what
  begins with a dot (the caches of the tools) does not."
  [_root settings path]
  (boolean (some #(if (= "." %) (not (str/starts-with? path ".")) (below? path %))
                 (dirs settings))))

(defn- prepare
  "Export under `dir` the classpath dependencies that call back into the
  project, the ones whose source the graph needs. `classpath` is the classpath
  of the test run; entries at or below `root` belong to the project."
  [{:keys [root settings classpath dir]}]
  (let [here (.getCanonicalPath (io/file root))
        entries (remove #(or (= % here) (below? % here))
                        (map #(.getCanonicalPath (io/file %)) classpath))
        modules (set (map classpath/path->ns
                          (keys (classpath/sources (map #(io/file root %) (dirs settings))))))]
    {:outside (classpath/export! (classpath/callbacks (classpath/sources entries) modules)
                                 (doto (io/file dir "outside") .mkdirs))}))

(defn- analyze
  [{:keys [root settings context]}]
  (clj/analyze {:root root
                :paths (:paths settings)
                :test-paths (:test-paths settings)
                :outside (:outside context)}))

(defn- source? [path] (clj/source-file? path))

(defn- unchanged?
  "A changed deps.edn that says the same to a run with the project's test
  aliases as the one committed at `since`."
  [root since settings path]
  (and (= "deps.edn" path)
       (try (clj/same-basis? (git/git root "show" (str since ":./deps.edn"))
                             (slurp (io/file root "deps.edn"))
                             (:aliases settings))
            (catch Exception _ false))))

(defn- test-name [subject] (symbol (:module subject)))

(defn- run-tests
  "Require the test namespaces `names` of the seam map {:root :settings :names
  :plan} and run those that load with clojure.test: {:outcome keyword}. One that
  does not load is :failed, or :not-run when a dependency is missing."
  [{:keys [names]}]
  (let [errors (into {} (for [n names
                              :let [error (try (require n) nil (catch Throwable t t))]
                              :when error]
                          [n error]))
        loaded (remove errors names)
        passed? (or (empty? loaded) (test/successful? (apply test/run-tests loaded)))
        causes (keep load-error/cause (vals errors))
        broken (remove (comp load-error/cause val) errors)
        what (when (seq loaded)
               (str (count causes) " of " (count names) " selected test namespaces not run"))]
    (binding [*out* *err*]
      (doseq [[n error] broken]
        (println (str "murmuration: " n " does not load: " (load-error/text error))))
      (run! println (outcome/lines (map #(cond-> % what (assoc :what what)) causes)))
      (flush))
    {:outcome (cond (or (not passed?) (seq broken)) :failed (seq causes) :not-run :else :green)}))

(def adapter
  "The Clojure project adapter murmuration.run calls."
  {:settings settings
   :dirs dirs
   :ignored-input? ignored-input?
   :prepare prepare
   :analyze analyze
   :source? source?
   :unchanged? unchanged?
   :test-name test-name
   :run-tests run-tests})
