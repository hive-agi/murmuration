(ns murmuration.run
  "Run the tests of a project that a change reaches, and no others.

  With murmuration on the classpath of the project's test run (see
  examples/shop):
    clojure ... -M:test -m murmuration.run    what the change reaches
      --since main    what differs from another revision
      --plan          say what would run and why, run nothing
      --format edn|json   with --plan: print the plan as one value, nothing else
      --tags a,b      Go build tags: wins over :tags in murmuration.edn
      --key TEXT      a fact outside the repository; part of the baseline key

  The change is what differs from HEAD, for Clojure. A Go project remembers its
  last green run: the change is what differs from that, and with none recorded
  everything runs (--plan then compares with HEAD).

  A revision named with --since must be one whose tests passed: what is skipped
  is skipped because it passed there. Such a run is not remembered.

  Settings, all optional, in murmuration.edn:
    :language the language adapter, told by the project's files when absent; for a
              dialect of Clojure see murmuration.adapter.dialect-project
    :paths, :test-paths, :run-tests  of a dialect: win over what it says itself
    :aliases  aliases of the test run, [:test] by default
    :tags     Go build tags, none by default
    :go-flags flags for go test, none by default
    :key      facts outside the repository, [] by default
    :aside    files, and directories ending in \"/\", that no test depends on
              unless its code reads files. Such a test is always selected."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.git :as git]
            [murmuration.adapter.last-run :as last-run]
            [murmuration.causes :as causes]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.outcome :as outcome])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util StringTokenizer)))

(defn- read-edn [root file]
  (let [f (io/file root file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(def adapters
  "Language keyword -> a delay that requires the adapter's namespace and
  yields the adapter, a murmuration.language, so a project loads only the
  adapter of its own language. A new language is added here and nowhere else in
  this namespace; a dialect of Clojure is not added here at all."
  {:clojure (delay @(requiring-resolve 'murmuration.adapter.clojure-project/adapter))
   :go (delay @(requiring-resolve 'murmuration.adapter.go-project/adapter))})

(defn- dialect-adapter
  "The adapter for a :language that names or is a dialect of Clojure, or nil."
  [language]
  ((requiring-resolve 'murmuration.adapter.dialect-project/adapter-of) language))

(def project-files
  "The file that tells the language of a project without a :language, the first
  one that is there. When none is, the :project-file of a dialect tells it."
  [["deps.edn" :clojure] ["go.mod" :go]])

(defn- dialect-files
  "[file language] for each dialect with a :project-file."
  []
  (sort (for [[language {:keys [project-file]}] @(requiring-resolve 'murmuration.adapter.dialects/all)
              :when project-file]
          [project-file language])))

(defn- told-by-files
  "The language that the files of the project in `root` tell."
  [root]
  (let [there? (fn [[file _]] (.isFile (io/file root file)))]
    (or (second (first (filter there? project-files)))
        (let [found (filter there? (dialect-files))]
          (when (next found)
            (throw (ex-info (str "murmuration: this project has a " (str/join " and a " (map first found))
                                 ": say which dialect it is with :language in murmuration.edn")
                            {:root (str root) :found found})))
          (second (first found)))
        (throw (ex-info (str "murmuration: cannot tell the language of this project: neither :language in murmuration.edn, "
                             (str/join ", " (map #(str "nor a " (first %)) (concat project-files (dialect-files)))) " is present")
                        {:root (str root)})))))

(defn adapter-for
  "The adapter for the project in `root`: :language from murmuration.edn, else
  the one its files tell, else an exception with one clear line."
  [root]
  (let [language (or (:language (read-edn root "murmuration.edn"))
                     (told-by-files root))]
    (or (some-> (get adapters language) force)
        (dialect-adapter language)
        (let [known (into (set (keys adapters))
                          (keys @(requiring-resolve 'murmuration.adapter.dialects/all)))]
          (throw (ex-info (str "murmuration: no adapter for language " language
                               "; known: " (str/join ", " (sort known)))
                          {:language language :known known}))))))

(defn settings
  "Where the source and the tests of the project in `root` are."
  [root]
  ((:settings (adapter-for root)) root (read-edn root "murmuration.edn")))

(defn- below?
  "Is `path` inside `dir`? \".\" is the whole project, so every relative path
  is below it."
  [path dir]
  (or (= dir ".") (= dir "")
      (or (= path dir) (str/starts-with? path (str dir "/")))))

(defn- file-subject-pred
  "A predicate: is `path` the file subject of `graphs`? A changed non-Go file
  that is a file subject moves that subject instead of moving everything."
  [graphs]
  (let [ids (set (for [g graphs
                       s (:subjects g)
                       :when (= :file (:kind s))]
                   (:id s)))]
    (fn [path] (contains? ids (str "file:" path)))))

(defn- set-aside?
  "Does the project's :aside name `path`, or a directory above it?"
  [{:keys [aside]} path]
  (boolean (some #(if (str/ends-with? % "/") (str/starts-with? path %) (= path %)) aside)))

(defn- aside-fn [root since adapter settings]
  (fn [path]
    (boolean
     (or (set-aside? settings path)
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
    :tags       optional vector of build tags overriding the project's :tags
    :key        optional vector of facts outside the repository, added to the
                project's :key; a recorded baseline whose key differs makes
                the whole domain run
    :state      optional last-run/state of the project now; computed here when
                absent and the recorded baseline is one of this adapter
    :everything optional reason, one line, to run the whole domain
    :ignored    optional, the files git ignored in the last green run of an
                adapter that does not remember its runs (path -> content hash,
                last-run/kept-ignored); for one that does, the record has them
  A test that skipped itself in the last green run proved nothing there, so it
  is selected again: its entry has a :note that says so, and no :why.
  Returns {:run [{:ns symbol :why [ids] :package p :test t}] :skip [symbols]
  :all? reason-or-nil :because [paths] :changed [paths] :moved? :single-tests?
  :always [{:cause text :tests [names]}] :language :tags :key :since :files
  :ignored}. :always is murmuration.causes/always. :files are those of the graph of
  now, relative to root. :ignored is what the next plan needs to
  see that an ignored file is gone, which no revision shows. :moved? is false
  when nothing differs from `since`, also not a file that git ignores and the
  graph holds; :single-tests? says that the entries are tests and not test namespaces."
  [{:keys [root since classpath tree tags key state everything ignored] :as args}]
  (let [adapter (or (:adapter args) (adapter-for root))
        edn (read-edn root "murmuration.edn")
        settings0 ((:settings adapter) root edn)
        settings (cond-> settings0
                   (contains? args :tags) (assoc :tags (vec (or tags []))))
        current-key (vec (sort (distinct (map str (concat (:key settings0) key)))))
        {:keys [baseline error]} (last-run/recorded root)
        recorded-key (vec (sort (distinct (map str (:key baseline)))))
        key-diff (when (and baseline (not= recorded-key current-key))
                   (vec (sort (concat (map #(str "+key " %) (remove (set recorded-key) current-key))
                                      (map #(str "-key " %) (remove (set current-key) recorded-key))))))
        current-tags (set (map str (:tags settings)))
        ;; a baseline that does not hold :tags counts as recorded with []
        recorded-tags (when baseline (set (map str (or (:tags baseline) []))))
        tags-diff (when (and baseline (not= recorded-tags current-tags))
                    (vec (sort (concat (map #(str "+tag " %) (remove recorded-tags current-tags))
                                       (map #(str "-tag " %) (remove current-tags recorded-tags))))))
        state-diff (when-let [own (last-run/own adapter baseline)]
                     (last-run/differences own (or state (last-run/state root adapter settings))))
        baseline-reason (when error (str "the baseline cannot be read: " error))
        outside (when-let [ob (:outside-build? adapter)] (ob root))
        dir (temp-dir)]
    (try
      (let [dirs (vec ((:dirs adapter) settings))
            context ((:prepare adapter) {:root root :settings settings
                                         :classpath classpath :dir dir})
            old-root (io/file dir "old")
            _ (git/export! root since old-root)
            _ (doseq [d dirs] (.mkdirs (io/file old-root d)))
            graphs [((:analyze adapter) {:root old-root :settings settings :context context :old? true})
                    ((:analyze adapter) {:root root :settings settings :context context})]
            changed (if tree
                      (git/changed-paths root since tree)
                      (git/changed-paths root since))
            build-input? (if-let [b (:build-input? adapter)]
                           (fn [p] (or (b old-root p) (b root p)))
                           (constantly false))
            in-graph? (set (keep :file (:subjects (second graphs))))
            ignored-input? (or (:ignored-input? adapter) (constantly false))
            ignored-now (when (or (:state adapter) (contains? args :ignored))
                          (last-run/ignored-files
                           root #(or (in-graph? %)
                                     (and (ignored-input? root settings %)
                                          (or (build-input? %) (not (set-aside? settings %)))))))
            lost (last-run/lost-files
                  root (or ignored (:ignored (last-run/own adapter baseline))) ignored-now in-graph?)
            analysed? (if-let [a (:analysed? adapter)]
                        (fn [p] (and (not (build-input? p))
                                     (a old-root p) (a root p)))
                        (fn [p] (and (not (build-input? p))
                                     ((:source? adapter) p)
                                     (some #(below? p %) dirs))))
            file-subject? (file-subject-pred graphs)
            {:keys [change unknown]}
            (git/->change {:old (first graphs) :new (second graphs) :paths changed
                           :analysed? analysed?
                           :build-input? build-input?
                           :aside? (fn [p] (and (not (build-input? p))
                                                (or (file-subject? p)
                                                    ((aside-fn root since adapter settings) p))))})
            change (cond-> change
                     (or key-diff tags-diff state-diff error outside everything (seq lost))
                     (assoc :affects-all? true))
            {:keys [value witness]} (graph/select graphs change (edges/test-ids (second graphs)))
            by-id (into {} (map (juxt :id identity)) (:subjects (second graphs)))
            name-of #(when-let [s (get by-id %)] ((:test-name adapter) s))
            parts-of (fn [s]
                       (when (and s (:test-parts adapter)) ((:test-parts adapter) s)))
            explain (graph/explainer graphs change)
            unproven (set (:skipped (last-run/own adapter baseline)))
            again? #(contains? unproven (str (name-of %)))
            run (vec (for [id (sort (concat (:selected value) (filter again? (:skipped value))))
                           :let [s (get by-id id)
                                 [pkg tname] (parts-of s)]]
                       (cond-> {:ns (name-of id) :why (explain id)}
                         pkg (assoc :package pkg :test tname)
                         (some-> (:only-compiled? adapter) (as-> only? (only? s))) (assoc :only-compiled? true)
                         (contains? (set (:skipped value)) id)
                         (assoc :note "skipped itself in the last green run"))))]
        {:run run
         :always (causes/always graphs run)
         :skip (mapv name-of (sort (remove again? (:skipped value))))
         :all? (cond
                 baseline-reason baseline-reason
                 outside (:reason outside)
                 everything everything
                 tags-diff (str "the baseline tags changed: " (str/join ", " tags-diff))
                 key-diff (str "the baseline key changed: " (str/join ", " key-diff))
                 state-diff (:reason state-diff)
                 (seq lost) "files that git ignores are new, changed or gone since the last green run:"
                 (:affects-all? witness) (:reason witness)
                 :else nil)
         :because (vec (concat unknown (when outside [(:because outside)]) (or tags-diff []) (or key-diff [])
                               (:because state-diff) (when error ["baseline.edn"])
                               (take 5 lost)
                               (when (> (count lost) 5) [(str "and " (- (count lost) 5) " more")])
                               (when (:affects-all? witness) (causes/moved-triggers graphs change))
                               (mapcat :unresolved graphs)))
         :ignored ignored-now
         :files in-graph?
         :changed changed
         :moved? (boolean (or (seq (:deltas change)) (:affects-all? change)))
         :single-tests? (boolean (:test-parts adapter))
         :language (or (:language adapter) :clojure)
         :tags (vec (:tags settings))
         :key current-key
         :since since})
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
  namespaces (or tests, when the run entries carry :test) run or are skipped,
  the reason when the whole domain runs, and one line for each test namespace
  or test with a shortest path from it to what moved. Last come the causes of
  the tests that every change selects.
  Names print short in the lines; the ids in the plan keep their language.
  A plan whose steps hold one language drops its prefix everywhere; a plan
  whose steps hold two or more keeps the prefix on every printed step."
  [{:keys [run skip all? because changed single-tests? always]}]
  (let [path-ids (vec (for [{:keys [why]} run
                            :when (not (or all? (nil? why)))
                            id (rest why)]
                        id))
        one-lang? (= 1 (count (distinct (keep lang-of path-ids))))
        tests? (boolean (or single-tests? (some :test run)))]
    (vec
     (concat
      [(str (plural (count changed) "changed file" "changed files") ", "
            (if tests?
              (plural (count run) "test" "tests")
              (plural (count run) "test namespace" "test namespaces"))
            " to run, "
            (count skip) " skipped")]
      (when all?
        [(str "everything runs: " all?
              (when (seq because)
                (str " " (str/join ", " (distinct because)))))])
      (for [{:keys [ns why note]} run
            :let [ns-str (str ns)
                  test-lang (some-> why first lang-of)
                  steps (when-not (or all? (nil? why)) (vec (rest why)))
                  path (when (seq steps)
                         (vec (keep-indexed
                               (fn [i id] (shown-id one-lang? ns-str test-lang
                                                    (zero? i) (< (inc i) (count steps)) id))
                               steps)))]]
        (str "  " ns-str
             (when note (str " (" note ")"))
             (when (seq path) (str " <- " (str/join " <- " path)))))
      (if tests?
        (causes/lines always "test" "tests")
        (causes/lines always "test namespace" "test namespaces"))))))

(defn- explain [found]
  (doseq [line (lines found)] (println line)))

(defn options
  "The command-line options as a map. :since is there only when --since is
  given. --format edn|json needs --plan: the value is the plan and nothing
  else, so it never mixes with test output."
  [args]
  (let [acc (loop [[a & more] args acc {}]
              (case a
                nil acc
                "--plan" (recur more (assoc acc :plan? true))
                "--since" (recur (rest more) (assoc acc :since (or (first more) "HEAD")))
                "--format" (let [f (first more)]
                             (when-not (#{"edn" "json"} f)
                               (throw (ex-info (str "unknown format " (pr-str f) "; known: edn, json") {})))
                             (recur (rest more) (assoc acc :format f)))
                "--tags" (let [v (first more)]
                           (when (or (nil? v) (str/starts-with? (str v) "--"))
                             (throw (ex-info "--tags needs a value: a comma-separated list of Go build tags" {})))
                           (let [ts (vec (remove str/blank?
                                                 (map str/trim (str/split (str v) #","))))]
                             (recur (rest more) (update acc :tags (fnil into []) ts))))
                "--key" (let [v (first more)]
                          (when (or (nil? v) (str/starts-with? (str v) "--"))
                            (throw (ex-info "--key needs a TEXT value" {})))
                          (recur (rest more) (update acc :key (fnil conj []) (str v))))
                (throw (ex-info (str "unknown argument " a
                                     ". Known: --since REVISION, --plan, --format edn|json, --tags a,b, --key TEXT")
                                {}))))]
    (when (and (:format acc) (not (:plan? acc)))
      (throw (ex-info "--format needs --plan: --format edn|json prints the plan as one value and nothing else, and runs nothing"
                      {})))
    acc))

(defn- test-parts
  "A test name as [package test-name]. A Go test name is a printed symbol
  \"<import path>.<TestName>\": the last dot splits it. A name with no slash
  is a Clojure namespace: it stands for itself as the package."
  [sym]
  (let [s (str sym)
        i (str/last-index-of s ".")]
    (if (and i (str/includes? s "/") (pos? i))
      [(subs s 0 i) (subs s (inc i))]
      [s s])))

(defn plan-data
  "The plan as one plain data value, the one `--plan --format edn|json`
  prints: the language, the tags, the since revision, the reason when
  everything runs and :because, what did it, the causes of the tests that every
  change selects (:always), the packages with their top-level test names and why each
  was selected, the skipped count, and :say \"nothing changed\" when nothing
  did. The package and the test name come from the run entry when the adapter
  supplied them (:package, :test from the subject itself), else from the
  printed name (test-parts)."
  [{:keys [run skip all? changed language tags since] :as found}]
  (let [entries (for [{:keys [ns why note package test]} run
                      :let [[pkg tname] (if package
                                          [package test]
                                          (test-parts ns))]]
                  {:package pkg :test tname :why why :note note})
        pkgs (->> entries
                  (group-by :package)
                  (sort-by (comp str first)))]
    {:language language
     :tags (vec tags)
     :since since
     :all? all?
     :because (if all? (vec (distinct (:because found))) [])
     :always (vec (:always found))
     :key (vec (:key found))
     :packages (vec (for [[pkg items] pkgs]
                      {:package pkg
                       :tests (vec (sort (map :test items)))
                       :why (into {}
                                  (for [{:keys [test why note]} items]
                                    [test
                                     (cond
                                       note note
                                       (seq why) (if (= "*" (last why))
                                                   (str "reads files or runs programs: "
                                                        (str/join " <- " why))
                                                   (vec why))
                                       :else nil)]))}))
     :skipped (count skip)
     :changed (vec changed)
     :say (cond
            (and (empty? run) (empty? all?) (empty? changed)) "nothing changed"
            (and (empty? run) (empty? all?)) "nothing selected"
            :else nil)}))

(defn- print-plan
  "Print the plan as one value and nothing else on stdout: EDN (default) or
  JSON."
  [data format]
  (case format
    "json" (println (json/generate-string data))
    (println (pr-str data)))
  (flush))

(defn- error-lines
  "What to print for an exception: the lines of the cause it carries, or its
  message on one line."
  [t]
  (if-let [cause (outcome/cause-in t)]
    (outcome/lines [cause])
    (let [s (str/replace (or (ex-message t) (str t)) #"\s+" " ")]
      [(if (str/starts-with? s "murmuration:") s (str "murmuration: " s))])))

(defn- comparison
  "What a run or a plan compares the working tree with, as arguments of `plan`.
    --since REVISION   that revision
    a recorded run     its tree, when the adapter remembers its runs
    no recorded run    a run takes everything; --plan compares with HEAD
  :state is there exactly when a green run may be recorded: a run against a
  named revision is not, since nothing here knows that its tests passed."
  [{:keys [since plan?]} root adapter settings]
  (let [remembers? (and (:state adapter) (nil? since))
        own (when remembers? (last-run/own adapter (:baseline (last-run/recorded root))))
        state (when (and remembers? (or own (not plan?)))
                (last-run/state root adapter settings))]
    (cond
      own {:since (:tree own) :tree (:tree state) :state state}
      state {:since (:tree state) :tree (:tree state) :state state
             :everything "no green run is recorded yet"}
      :else {:since (or since "HEAD")})))

(defn execute
  "What `-main` does, returning the exit code: make the plan for `opts` in
  directory `root` and print it, then run the selected tests with the
  adapter's :run-tests unless --plan was asked. The runner receives one map
  {:root :settings :names :plan} and answers what murmuration.outcome/of reads.
  An adapter with :compile also has to answer for the whole project, since a
  package without a selected test may not compile; it is not asked when nothing
  moved since the recorded run. An adapter with :preflight is asked before the
  first test for a cause that is sure to stop them. The code is that of the
  outcome: 0 green, 1 failed, 2 not run. A green run of an adapter that
  remembers its runs is recorded, with the state the project had before the
  tests ran, if it still has it, the files it needs that git ignores, and the
  names of the tests that skipped themselves (:skipped of the runner's map). Of
  a green run of another adapter only the ignored files are kept."
  [opts root]
  (let [adapter (adapter-for root)
        entries (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path")
                                                   java.io.File/pathSeparator))
        settings (cond-> ((:settings adapter) root (read-edn root "murmuration.edn"))
                   (contains? opts :tags) (assoc :tags (vec (:tags opts))))
        {:keys [state] :as compared} (comparison opts root adapter settings)
        found (plan (cond-> (merge {:root root :classpath entries :adapter adapter} compared)
                      (contains? opts :tags) (assoc :tags (:tags opts))
                      (:key opts) (assoc :key (:key opts))
                      (nil? (:state adapter)) (assoc :ignored (last-run/kept-ignored root))))
        names (map :ns (:run found))]
    (if (:format opts)
      (print-plan (plan-data found) (:format opts))
      (explain found))
    (if (:plan? opts)
      0
      (let [compile (when (or (nil? state) (:moved? found)) (:compile adapter))
            seam {:root root :settings settings}
            stop (when-let [preflight (and (or (seq names) compile) (:preflight adapter))]
                   (preflight seam))
            r (cond
                stop {:outcome :not-run}
                (seq names) ((:run-tests adapter) (assoc seam :names names :plan found))
                :else true)
            tested (outcome/of r)
            ended (if (and compile (= :green tested)) (outcome/of (compile seam)) tested)
            ok? (= :green ended)]
        (when stop
          (binding [*out* *err*] (run! println (outcome/lines [stop])) (flush)))
        (when (and ok? (nil? (:state adapter)))
          (last-run/keep-ignored! root (:ignored found)))
        (when (and ok? state)
          (last-run/record-same! root adapter settings state
                                 {:key (:key found)
                                  :ignored (:ignored found)
                                  :skipped (vec (:skipped (when (map? r) r)))}
                                 (fn [path]
                                   (and (set-aside? settings path)
                                        (not (contains? (:files found) path))
                                        (not (when-let [input? (:build-input? adapter)]
                                               (input? root path)))))))
        (outcome/exit-codes ended)))))

(defn exit-code
  "`execute` for the command line `args` in `root`; an exception is printed on
  stderr, and its code is 2: murmuration could not do its work."
  [args root]
  (try
    (execute (options args) root)
    (catch Throwable t
      (binding [*out* *err*]
        (run! println (error-lines t))
        (flush))
      2)))

(defn -main [& args]
  (let [code (exit-code args ".")]
    (flush)
    (shutdown-agents)
    (System/exit code)))
