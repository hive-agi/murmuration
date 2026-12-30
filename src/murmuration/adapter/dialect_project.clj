(ns murmuration.adapter.dialect-project
  "The project adapter of a dialect of Clojure: a murmuration.dialect in, a
  murmuration.language out. It knows no dialect by name.

  In murmuration.edn, :language names the dialect:
    a keyword            one of murmuration.adapter.dialects
    a qualified symbol   a var on the classpath that holds a dialect
    a map                a dialect written there, its :run-tests as the words of
                         a command
  and :paths, :test-paths and :run-tests, when they are there, win over what the
  dialect says."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.classpath :as classpath]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.dialects :as dialects]
            [murmuration.adapter.program :as program]
            [murmuration.dialect :as dialect]
            [murmuration.language :as language]))

(defn- settings
  "Where the source and the tests of the project in `root` are, and how its
  tests run. An exception when no test directory exists: a run without tests
  must not look like a green one."
  [{:keys [id layout run-tests]} root edn]
  (let [found (merge (if (map? layout) layout (layout root edn))
                     (select-keys edn [:paths :test-paths]))
        {:keys [test-paths]} (language/checked dialect/Directories (str "the layout of " id) found)
        command (some->> (:run-tests edn)
                         (language/checked dialect/Command ":run-tests of murmuration.edn"))]
    (when-not (some #(.isDirectory (io/file root %)) test-paths)
      (throw (ex-info (str "murmuration: no test directory: " (str/join ", " test-paths)
                           "; name it with :test-paths in murmuration.edn")
                      {:test-paths test-paths})))
    (assoc found
           :aside (or (:aside edn) [])
           :run-tests (or command run-tests))))

(defn- dirs [{:keys [paths test-paths]}] (distinct (concat paths test-paths)))

(defn- below? [path dir] (str/starts-with? path (str dir "/")))

(defn- ignored-input?
  "Is `path`, a file that git ignores, in a directory of the project's source or
  tests, and not in a cache that the runtime writes there?"
  [_root {:keys [caches] :as settings} path]
  (boolean (and (some #(below? path %) (dirs settings))
                (not-any? #(str/includes? (str "/" path) (str "/" % "/")) caches))))

(defn- run-command
  "Run a dialect/Command. Its exit code is the whole answer: 0 says that every
  one of the names ran and passed."
  [command {:keys [root names files]}]
  (let [ok? (zero? (:exit (program/verdict {:root root :argv (dialect/words command names files)})))]
    {:ok? ok? :ran (when ok? names)}))

(defn- run-tests
  "Run the selected test namespaces the way the settings say. {:ok? true} when
  every test passed and the runner vouches for every name: one that did not run
  says nothing about the change."
  [id {:keys [root settings names]}]
  (let [runner (or (:run-tests settings)
                   (throw (ex-info (str "murmuration: the tests of " id " are not run from here yet: say how"
                                        " with :run-tests in murmuration.edn, a command such as"
                                        " [\"program\" \"test\" :names], or use --plan")
                                   {:dialect id})))
        file #(when-let [path (:file (meta %))]
                (when (.isFile (io/file root path)) path))
        ;; a runner may leave out a name for what its file is: there must be one
        {:keys [ok? ran]} (if (every? file names)
                            ((if (vector? runner) (partial run-command runner) runner)
                             {:root root :settings settings :names names :files (mapv file names)})
                            {:ok? true :ran (filter file names)})
        silent (remove (set (map str ran)) (map str names))]
    (when (and ok? (seq silent))
      (println "murmuration: these did not run:" (str/join ", " silent)))
    {:ok? (boolean (and ok? (empty? silent)))}))

(defn adapter
  "The adapter murmuration.run calls for a project of `dialect`."
  [dialect]
  (let [{:keys [id syntax names unchanged?] :as dialect}
        (language/checked dialect/Dialect "the dialect" dialect)
        entries (or (:classpath dialect) :classpath)
        source? #(dialect/source? syntax %)]
    {:language id
     :settings (fn [root edn] (settings dialect root edn))
     :dirs dirs
     :ignored-input? ignored-input?
     :prepare (fn [{:keys [root settings dir] :as seam}]
                {:outside (classpath/outside!
                           {:root root :dirs (dirs settings) :dir dir :source? source?
                            :classpath (entries (select-keys seam [:root :settings :classpath]))})})
     :analyze (fn [{:keys [root settings context]}]
                (clj/analyze {:root root
                              :paths (:paths settings)
                              :test-paths (:test-paths settings)
                              :outside (:outside context)
                              :dialect {:syntax syntax :names (or names {})}}))
     :source? source?
     :unchanged? (or unchanged? (constantly false))
     ;; the file goes with the name: some runners take files
     :test-name (fn [{:keys [module file]}] (with-meta (symbol module) {:file file}))
     :run-tests (fn [seam] (run-tests id seam))}))

(defn- named
  "The dialect that a :language stands for, or nil."
  [language]
  (cond
    (map? language) language
    (qualified-symbol? language) (some-> (requiring-resolve language) deref)
    :else (get dialects/all language)))

(defn adapter-of
  "The adapter for the :language of a murmuration.edn, or nil when it stands for
  no dialect."
  [language]
  (some-> (named language) adapter))
