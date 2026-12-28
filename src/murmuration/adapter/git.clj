(ns murmuration.adapter.git
  "Two revisions of a repository into a neutral change. `->change` is pure; the
  other functions run git, which only reads the repository."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [murmuration.outcome :as outcome]
            [murmuration.subject :as subject]))

(defn- by-id [graph]
  (into {} (map (juxt :id identity)) (:subjects graph)))

(defn subject-deltas
  "What differs between the subjects of two graphs, by their hashes. A subject
  that only one of them has is a delta with one side missing."
  [old new]
  (let [o (by-id old)
        n (by-id new)
        hashes #(select-keys % [:interface-hash :body-hash])]
    (vec (for [id (sort (distinct (concat (keys o) (keys n))))
               :let [a (o id) b (n id)]
               :when (not= (hashes a) (hashes b))]
           {:id id
            :old-interface (:interface-hash a) :new-interface (:interface-hash b)
            :old-body (:body-hash a) :new-body (:body-hash b)}))))

(def ^:private prose-endings
  [".md" ".adoc" ".txt" ".png" ".svg"
   "LICENSE" "NOTICE" "CODEOWNERS" ".gitignore" ".gitattributes"])

(defn prose?
  "Files no build or test tool reads by itself. Code that reads files is an
  always-moved subject, so a test that reads one of these is still selected."
  [path]
  (boolean (or (some #(str/ends-with? path %) prose-endings)
               (some #(str/starts-with? path %) [".github/" "docs/"]))))

(defn ->change
  "The change between two graphs and the paths git names.
    :analysed?     predicate: is this path a source file of the graphs?
    :aside?        predicate: does the project declare that no test depends on
                   this path, unless its code reads files? None by default.
    :build-input?  predicate: is this path one the build reads itself (a
                   language adapter says so)? Such a path is unknown, so a
                   change to it runs everything; neither prose? nor :aside?
                   hides it.
  Every path adds a file delta {:id \"file:<path>\"} to the change: an
  analysed file whose subjects did not move (a comment, a file behind another
  build tag) still leaves a trace, and the change is non-empty, so uncertain
  lookups move. An aside path is a file subject too. Any other file that is
  not analysed (deps.edn, runner and linter settings, data, resources) moves
  everything; those paths are the second value, so a report can say why."
  [{:keys [old new paths analysed? aside? build-input? rev]}]
  (let [others (remove analysed? paths)
        build? (or build-input? (constantly false))
        apart? (fn [p] (and (not (build? p))
                            (or (prose? p) (boolean (when aside? (aside? p))))))
        unknown (vec (sort (remove apart? others)))]
    {:change (cond-> {:rev (or rev 1)
                      :deltas (into (subject-deltas old new)
                                    (map (fn [p] {:id (subject/file-id p)}))
                                    paths)}
               (seq unknown) (assoc :affects-all? true))
     :unknown unknown}))

(defn- sh
  "Run a program; one that is not there is an exception that says so."
  [& command]
  (try
    (apply shell/sh command)
    (catch java.io.IOException e
      (throw (if-let [cause (outcome/missing-program (ex-message e))]
               (outcome/error cause)
               e)))))

(defn git
  "Run git in `root`; its output, or an exception with git's own message."
  [root & args]
  (let [{:keys [exit out err]} (apply sh "git" "-C" (str root) args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git failed: " (str/trim err)) {:args args :exit exit})))
    out))

(defn- paths-of
  "The paths in git's -z output."
  [out]
  (->> (partition-by #(= \u0000 %) out)
       (remove #(= \u0000 (first %)))
       (mapv #(apply str %))))

(defn changed-paths
  "Paths that differ between two revisions, or between `old` and the working
  tree with its untracked files. Relative to `root`, which may be a directory
  inside the repository. A rename is its two paths."
  ([root old]
   (into (paths-of (git root "diff" "--name-only" "--no-renames" "--relative" "-z" old "--" "."))
         (paths-of (git root "ls-files" "--others" "--exclude-standard" "-z"))))
  ([root old new]
   (paths-of (git root "diff" "--name-only" "--no-renames" "--relative" "-z" old new "--" "."))))

(defn export!
  "Write the files of revision `rev` under `dir`, without touching a checkout."
  [root rev dir]
  (.mkdirs (io/file dir))
  (let [tar (str (io/file dir ".export.tar"))]
    (git root "archive" "--format=tar" "-o" tar rev)
    (let [{:keys [exit err]} (sh "tar" "-xf" tar "-C" (str dir))]
      (io/delete-file tar true)
      (when-not (zero? exit)
        (throw (ex-info (str "tar failed: " err) {:rev rev}))))
    dir))
