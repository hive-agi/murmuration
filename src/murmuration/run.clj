(ns murmuration.run
  "Run the tests of a Clojure project that a change reaches, and no others.

  With murmuration on the classpath of the project's test run (see
  examples/shop):
    clojure ... -M:test -m murmuration.run    what differs from HEAD
      --since main    what differs from another revision
      --plan          say what would run and why, run nothing

  The revision must be one whose tests passed: what is skipped is skipped
  because it passed there.

  Settings, all optional, in murmuration.edn:
    :language the language adapter, :clojure when absent
    :aliases  aliases of the test run, [:test] by default
    :aside    files, and directories ending in \"/\", that no test depends on
              unless its code reads files. Such a test is always selected."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util StringTokenizer)))

(defn- read-edn [root file]
  (let [f (io/file root file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(def adapters
  "Language keyword -> a delay that requires the adapter's namespace and
  yields the adapter, so a project loads only the adapter of its own language.
  A new language is added here and nowhere else in this namespace."
  {:clojure (delay @(requiring-resolve 'murmuration.adapter.clojure-project/adapter))})

(defn adapter-for
  "The adapter for the project in `root`: :language from murmuration.edn,
  else :clojure when the project has a deps.edn, else an exception with one
  clear line."
  [root]
  (let [language (or (:language (read-edn root "murmuration.edn"))
                     (when (some-> (io/file root "deps.edn") .isFile) :clojure))
        make (get adapters language)]
    (cond
      (nil? language)
      (throw (ex-info "murmuration: cannot tell the language of this project: neither :language in murmuration.edn nor a deps.edn is present" {:root (str root)}))

      (nil? make)
      (throw (ex-info (str "murmuration: no adapter for language " language
                           "; known: " (str/join ", " (sort (keys adapters))))
                      {:language language :known (set (keys adapters))}))

      :else (force make))))

(defn settings
  "Where the source and the tests of the project in `root` are."
  [root]
  ((:settings (adapter-for root)) root (read-edn root "murmuration.edn")))

(defn- below? [path dir] (str/starts-with? path (str dir "/")))

(defn- aside-fn [root since adapter {:keys [aside] :as settings}]
  (fn [path]
    (boolean
     (or (some #(if (str/ends-with? % "/") (str/starts-with? path %) (= path %)) aside)
         (try ((:unchanged? adapter) root since settings path)
              (catch Exception _ false))))))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "murmuration" (make-array FileAttribute 0))))

(defn- delete-tree [dir]
  (doseq [f (reverse (file-seq dir))] (io/delete-file f true)))

(defn plan
  "What the difference between `since` and the working tree in `root` selects.
    :classpath  entries of the test run; its dependencies that call back into
                the project are read from there
    :tree       optional git tree id of the working tree; when given, what
                changed is the diff between `since` and this tree (`since` may
                itself be a tree id), not between `since` and the files
    :adapter    optional adapter value; default (adapter-for root)
  Returns {:run [{:ns symbol :why [ids]}] :skip [symbols] :all? reason-or-nil
  :because [paths] :changed [paths]}."
  [{:keys [root since classpath tree] :as args}]
  (let [adapter (or (:adapter args) (adapter-for root))
        edn (read-edn root "murmuration.edn")
        settings ((:settings adapter) root edn)
        dir (temp-dir)]
    (try
      (let [dirs (vec ((:dirs adapter) settings))
            context ((:prepare adapter) {:root root :settings settings
                                         :classpath classpath :dir dir})
            graph-of #((:analyze adapter) {:root % :settings settings :context context})
            old-root (io/file dir "old")
            _ (git/export! root since old-root)
            _ (doseq [d dirs] (.mkdirs (io/file old-root d)))
            graphs [(graph-of old-root) (graph-of root)]
            changed (if tree
                      (git/changed-paths root since tree)
                      (git/changed-paths root since))
            {:keys [change unknown]}
            (git/->change {:old (first graphs) :new (second graphs) :paths changed
                           :analysed? (fn [p] (and ((:source? adapter) p)
                                                   (some #(below? p %) dirs)))
                           :aside? (aside-fn root since adapter settings)})
            {:keys [value witness]} (graph/select graphs change (edges/test-ids (second graphs)))
            by-id (into {} (map (juxt :id identity)) (:subjects (second graphs)))
            name-of #(when-let [s (get by-id %)] ((:test-name adapter) s))]
        {:run (vec (for [id (sort (:selected value))]
                     {:ns (name-of id) :why (graph/why graphs change id)}))
         :skip (mapv name-of (sort (:skipped value)))
         :all? (when (:affects-all? witness) (:reason witness))
         :because (vec (concat unknown (mapcat :unresolved graphs)))
         :changed changed})
      (finally (delete-tree dir)))))

(defn- plural
  "A count with its noun, singular when the count is 1."
  [n one many]
  (str n " " (if (= 1 n) one many)))

(defn- split-lang
  "A subject id as [language rest], or [nil id] when it has no language
  prefix. A test subject id, \"test:<lang>:<module>\", keeps its \"test:\"
  marker in the rest."
  [id]
  (let [test? (str/starts-with? id "test:")
        body (if test? (subs id 5) id)
        i (str/index-of body ":")]
    (if (and i (> i 0) (not (contains? #{"file" "resource"} (subs body 0 i))))
      [(subs body 0 i) (str (when test? "test:") (subs body (inc i)))]
      [nil id])))

(defn- lang-of [id] (first (split-lang id)))
(defn- short-id [id] (second (split-lang id)))

(defn- shown-id
  "How one id of a path reads on the line: without the language prefix when
  every step of the plan holds one language, with it when the plan holds two
  or more. On the first step, the test namespace the line already names is
  dropped, keeping the language when the plan holds several. \"itself\" when
  that first step is the test namespace's own module and no step follows it;
  nil when more steps follow on the same module."
  [one-lang? ns-str test-lang first? more? id]
  (let [s (short-id id)
        lang (lang-of id)
        slash (str/index-of s "/")
        module (if slash (subs s 0 slash) s)
        own? (and first? (= module ns-str) (= lang test-lang))]
    (if own?
      (if slash
        (str (when-not one-lang? (str lang ":")) (subs s (inc slash)))
        (if more? nil "itself"))
      (if one-lang? s (str (when lang (str lang ":")) s)))))

(defn lines
  "The lines that `explain` prints for a plan: what changed and how many test
  namespaces run or are skipped, the reason when the whole domain runs, and one
  line for each test namespace with a shortest path from it to what moved.
  Names print short in the lines; the ids in the plan keep their language.
  A plan whose steps hold one language drops its prefix everywhere; a plan
  whose steps hold two or more keeps the prefix on every printed step."
  [{:keys [run skip all? because changed]}]
  (let [path-ids (vec (for [{:keys [why]} run
                            :when (not (or all? (nil? why)))
                            id (rest why)]
                        id))
        one-lang? (= 1 (count (distinct (keep lang-of path-ids))))]
    (vec
     (concat
      [(str (plural (count changed) "changed file" "changed files") ", "
            (plural (count run) "test namespace" "test namespaces") " to run, "
            (count skip) " skipped")]
      (when all?
        [(str "everything runs: " all?
              (when (seq because)
                (str " " (str/join ", " (distinct because)))))])
      (for [{:keys [ns why]} run
            :let [ns-str (str ns)
                  test-lang (some-> why first lang-of)
                  steps (when-not (or all? (nil? why)) (vec (rest why)))
                  path (when (seq steps)
                         (vec (keep-indexed
                               (fn [i id] (shown-id one-lang? ns-str test-lang
                                                    (zero? i) (< (inc i) (count steps)) id))
                               steps)))]]
        (str "  " ns-str
             (when (seq path) (str " <- " (str/join " <- " path)))))))))

(defn- explain [found]
  (doseq [line (lines found)] (println line)))

(defn- options [args]
  (loop [[a & more] args acc {:since "HEAD"}]
    (case a
      nil acc
      "--plan" (recur more (assoc acc :plan? true))
      "--since" (recur (rest more) (assoc acc :since (or (first more) "HEAD")))
      (throw (ex-info (str "unknown argument " a ". Known: --since REVISION, --plan") {})))))

(defn -main [& args]
  (let [{:keys [since plan?]} (options args)
        adapter (adapter-for ".")
        entries (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path")
                                                   java.io.File/pathSeparator))
        found (plan {:root "." :since since :classpath entries :adapter adapter})
        names (map :ns (:run found))]
    (explain found)
    (let [failed? (when (and (seq names) (not plan?))
                    (not ((:run-tests adapter) names)))]
      (shutdown-agents)
      (System/exit (if failed? 1 0)))))
