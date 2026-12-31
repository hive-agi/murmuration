(ns murmuration.adapter.clojure-project
  "The Clojure project adapter: what murmuration.run needs to know about a
  project whose build is deps.edn and whose tests run with clojure.test.

  `adapter` is the map of functions murmuration.run calls:
    :settings   the deps.edn part of the settings, with the :aside and the
                :kondo-exports of murmuration.edn
    :dirs       the directories the graph covers, relative to root
    :prepare    the classpath dependencies that call back into the project and
                the clj-kondo configs on the classpath, read once and written
                under a temporary directory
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
            [murmuration.adapter.kondo-exports :as exports]
            [murmuration.adapter.load-error :as load-error]
            [murmuration.adapter.project-names :as project-names]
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
  (let [{:keys [aliases aside kondo-exports]} edn
        aliases (or aliases [:test])
        deps (file-edn root "deps.edn")]
    {:aliases aliases
     :aside (or aside [])
     :kondo-exports (not (false? kondo-exports))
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

(defn- build-input?
  "Is `path` part of a clj-kondo config that the project itself exports? Both
  states are read with the export of now, hooks included, so a changed one runs
  everything."
  [_root path]
  (str/includes? (str "/" path) "/clj-kondo.exports/"))

(defn- prepare
  "What both states of the project are read with, taken from `classpath`, the
  classpath of the test run, and written under `dir`:
    :outside  the source of the dependencies that call back into the project;
              entries at or below `root` belong to the project
    :exports  the clj-kondo configs the entries export, unless the project's
              :kondo-exports is false
    :say      prints a line on *err*, the same line once"
  [{:keys [settings classpath dir] :as seam}]
  (let [said (atom #{})
        say (fn [line]
              (when-not (contains? (first (swap-vals! said conj line)) line)
                (binding [*out* *err*] (println line))))
        exports (when (:kondo-exports settings)
                  (exports/from-classpath classpath (io/file dir "exports")))]
    (doseq [what (:broken exports)]
      (say (str "murmuration: a clj-kondo config on the classpath cannot be read, its macros stay unknown: "
                what)))
    {:outside (classpath/outside! (assoc (select-keys seam [:root :classpath :dir])
                                         :dirs (dirs settings)))
     :exports exports
     :say say}))

(defn- analyze
  [{:keys [root settings context]}]
  (clj/analyze {:root root
                :paths (:paths settings)
                :test-paths (:test-paths settings)
                :outside (:outside context)
                :exports (:exports context)
                :say (:say context)}))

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

(defn own-namespace?
  "A predicate: is a namespace of this name the project's own, by the source and
  test directories of `settings` in `root` and the test namespaces `names`?"
  [root settings names]
  (project-names/own-namespace? root (when root (dirs settings)) names))

(defn- run-tests
  "Require the test namespaces `names` of the seam map {:root :settings :names
  :plan}, say which did not load and why, and run the others with clojure.test:
  {:outcome keyword}. One that does not load is :failed, or :not-run when a
  dependency is missing. A test run that throws is :failed."
  [{:keys [root settings names]}]
  (let [own? (own-namespace? root settings names)
        errors (load-error/load-all names)
        loaded (remove (set (map first errors)) names)
        causes (keep #(load-error/cause (second %) own?) errors)
        broken (remove #(load-error/cause (second %) own?) errors)
        what (when (< (count causes) (count names))
               (str (count causes) " of " (count names) " selected test namespaces not run"))]
    (binding [*out* *err*]
      (doseq [said (distinct (map (comp load-error/text second) broken))
              :let [[[n] & more] (filter #(= said (load-error/text (second %))) broken)]]
        (println (str "murmuration: " n " does not load: " said
                      (when more
                        (str " (" (count more) " more test namespace" (when (next more) "s")
                             " with the same error)")))))
      (run! println (outcome/lines (map #(cond-> % what (assoc :what what)) causes)))
      (flush))
    (let [passed? (try (or (empty? loaded) (test/successful? (apply test/run-tests loaded)))
                       (catch Throwable t
                         (binding [*out* *err*]
                           (println "murmuration: the test run raised:" (load-error/text t))
                           (flush))
                         false))]
      {:outcome (cond (or (not passed?) (seq broken)) :failed (seq causes) :not-run :else :green)})))

(def adapter
  "The Clojure project adapter murmuration.run calls."
  {:settings settings
   :dirs dirs
   :ignored-input? ignored-input?
   :build-input? build-input?
   :prepare prepare
   :analyze analyze
   :source? source?
   :unchanged? unchanged?
   :test-name test-name
   :run-tests run-tests})
