(ns murmuration.adapter.baseline
  "The state of a project whose tests all passed, so a later run may skip what
  the change cannot reach.

  The state is the working tree as a git tree id (untracked files included,
  ignored files not), the test aliases, the Java version and the murmuration
  version. It is kept in <git-dir>/murmuration/baseline.edn, outside the
  working tree, one entry per project directory: no commit can hold it, and
  each worktree has its own. The user's index, HEAD, branches and stash are
  never touched."
  (:refer-clojure :exclude [load])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [murmuration.adapter.git :as git])
  (:import (java.io File)
           (java.net URLDecoder)
           (java.nio.file CopyOption Files StandardCopyOption)))

(defn- git-out [root & args]
  (str/trim (apply git/git root args)))

(defn- git-dir [root]
  (git-out root "rev-parse" "--absolute-git-dir"))

(defn- project-key
  "The project's directory in the repository: \".\" at the top, otherwise its
  path without a trailing slash."
  [root]
  (let [prefix (git-out root "rev-parse" "--show-prefix")]
    (if (str/blank? prefix) "." (str/replace prefix #"/$" ""))))

(defn record-file
  "Where the project's baseline record lives: inside git's own directory, so
  it is outside the working tree."
  [root]
  (io/file (git-dir root) "murmuration" "baseline.edn"))

(defn current-tree
  "The working tree as a git tree id, untracked files included and ignored
  files not. The index is copied to a temporary file and `git add -A` and
  `git write-tree` run with GIT_INDEX_FILE pointing at the copy; the user's
  index, HEAD, branches and stash are left as they are."
  [root]
  (let [index (io/file (git-dir root) "index")
        tmp (File/createTempFile "murmuration-index" ".tmp")]
    (try
      (if (.isFile index)
        (Files/copy (.toPath index) (.toPath tmp)
                    (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))
        (.delete tmp))
      (let [env {"GIT_INDEX_FILE" (.getAbsolutePath tmp)}
            add (shell/sh "git" "-C" (str root) "add" "-A" :env env)]
        (when-not (zero? (:exit add))
          (throw (ex-info (str "git add failed: " (str/trim (:err add)))
                          {:exit (:exit add)})))
        (let [written (shell/sh "git" "-C" (str root) "write-tree" :env env)]
          (when-not (zero? (:exit written))
            (throw (ex-info (str "git write-tree failed: " (str/trim (:err written)))
                            {:exit (:exit written)})))
          (str/trim (:out written))))
      (finally (.delete tmp)))))

(defn- read-edn [root file]
  (let [f (io/file root file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn- aliases-of [root settings]
  (vec (distinct (map keyword
                       (or (:aliases settings)
                           (:aliases (read-edn root "murmuration.edn"))
                           [:test])))))

(defn- version-in [dir]
  (let [f (io/file dir "VERSION")]
    (when (.isFile f)
      (let [v (str/trim (slurp f))]
        (when (seq v) v)))))

(defn- pom-version []
  (when-let [r (io/resource "META-INF/maven/murmuration/murmuration/pom.properties")]
    (with-open [rdr (io/reader r)]
      (some (fn [line]
              (let [[k v] (str/split (str/trim line) #"=" 2)]
                (when (= "version" k) v)))
            (line-seq rdr)))))

(defn- source-root []
  (let [s (str (io/resource "murmuration/adapter/baseline.clj"))]
    (when (str/starts-with? s "file:")
      (let [p (URLDecoder/decode (subs s 5) "UTF-8")
            i (str/index-of p "/murmuration/adapter/baseline.clj")]
        (when i (subs p 0 i))))))

(defn version
  "The murmuration version: VERSION beside the checkout's src, the jar's pom, or
  \"unknown\" when neither can be read."
  []
  (or (try
        (when-let [root (source-root)]
          (or (version-in root)
              (version-in (io/file root ".."))))
        (catch Exception _ nil))
      (try (pom-version) (catch Exception _ nil))
      "unknown"))

(defn state
  "The state of the project in `root` now. `settings` is murmuration.run/settings
  (its :aliases are used); read from murmuration.edn when absent."
  ([root] (state root nil))
  ([root settings]
   {:tree (current-tree root)
    :aliases (aliases-of root settings)
    :java (System/getProperty "java.version")
    :murmuration (version)}))

(defn usable?
  "May a recorded state be compared with the current one? Everything the result
  depends on must agree: the test aliases, the Java version and the murmuration
  version. The tree is what changes from run to run and is not compared."
  [recorded now]
  (boolean
   (and (map? recorded) (map? now)
        (string? (:tree recorded))
        (= (dissoc recorded :tree) (dissoc now :tree)))))

(defn- tree-exists? [root tree]
  (try
    (zero? (:exit (shell/sh "git" "-C" (str root) "cat-file" "-e" (str tree "^{tree}"))))
    (catch Exception _ false)))

(defn load
  "The recorded state of the project in `root`, or nil when there is none, it
  cannot be read, or the tree it names is no longer in the repository."
  [root]
  (try
    (let [f (record-file root)
          data (when (.isFile f) (edn/read-string (slurp f)))
          s (get data (project-key root))]
      (when (and (map? s) (string? (:tree s)) (tree-exists? root (:tree s)))
        s))
    (catch Exception _ nil)))

(defn save!
  "Record the state of the project in `root`, keeping other project directories'
  entries in the same repository."
  [root state]
  (let [f (record-file root)
        dir (.getParentFile f)
        _ (.mkdirs dir)
        data (assoc (try
                      (if (.isFile f) (edn/read-string (slurp f)) {})
                      (catch Exception _ {}))
                    (project-key root) state)
        tmp (File/createTempFile "baseline" ".edn" dir)]
    (spit tmp (pr-str data))
    (try
      (Files/move (.toPath tmp) (.toPath f)
                  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                                          StandardCopyOption/ATOMIC_MOVE]))
      (catch Exception _
        (Files/move (.toPath tmp) (.toPath f)
                    (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))
    state))
