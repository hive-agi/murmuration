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
           (java.lang.management ManagementFactory)
           (java.net URLDecoder)
           (java.nio.file CopyOption Files StandardCopyOption)))

(defn- git-out [root & args]
  (str/trim (apply git/git root args)))

(defn- git-dir [root]
  (git-out root "rev-parse" "--absolute-git-dir"))

(defn project-key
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
        ;; with its time: git reads again what was changed as late as the index
        (Files/copy (.toPath index) (.toPath tmp)
                    (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                                            StandardCopyOption/COPY_ATTRIBUTES]))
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
  (when-let [r (io/resource "META-INF/maven/io.github.hive-agi/murmuration/pom.properties")]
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

(defn- file-stamp [^File f]
  [(str (.getName f)) (.length f) (.lastModified f)])

(defn- tree-stamp
  "Files under `dir` as [relative-path size last-modified], sorted, skipping
  .git and .cpcache. When `ignored-only?` is true, only the files git
  ignores under it."
  [^File root ^File dir ignored-only?]
  (let [base (.toPath dir)]
    (if ignored-only?
      ;; a git failure is thrown: the caller then runs everything
      (let [rel (str (.relativize (.toPath root) base))
            rel (if (str/blank? rel) "." rel)
            out (git-out root "ls-files" "-o" "-i" "--exclude-standard" "-z" "--" rel)
            paths (remove str/blank? (str/split out #"\u0000"))]
        (sort (for [p paths
                    :let [f (io/file root p)]
                    :when (.isFile f)]
                [(str (.relativize (.toPath root) (.toPath f)))
                 (.length f) (.lastModified f)])))
      (sort
       (for [^File f (file-seq dir)
             :let [rel (str (.relativize base (.toPath f)))]
             :when (and (.isFile f)
                        (not (str/starts-with? rel ".git"))
                        (not (str/starts-with? rel ".cpcache")))]
         [rel (.length f) (.lastModified f)])))))

(defn- sha256 [s]
  (let [d (java.security.MessageDigest/getInstance "SHA-256")
        bs (.digest d (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) bs))))

(defn- parse-ls-tree
  "The [mode path] pairs of `git ls-tree -r -z --full-tree` output."
  [out]
  (vec (for [entry (remove str/blank? (str/split out #"\u0000"))
             :let [[meta path] (str/split entry #"\t" 2)
                   mode (first (str/split meta #" "))]]
         [mode path])))

(defn- target-stamp
  "What a symbolic link resolves to, its canonical path taken once so a link
  cycle cannot recur: \"missing\" when nothing is there, [size last-modified]
  for a file, and the files under it for a directory."
  [^File top ^File link]
  (let [canonical (try (.getCanonicalFile link) (catch Exception _ nil))]
    (cond
      (nil? canonical) "missing"
      (.isFile canonical) [(.length canonical) (.lastModified canonical)]
      (.isDirectory canonical) (tree-stamp top canonical false)
      :else "missing")))

(defn- outside-git-stamps
  "What the tree id cannot see. A tracked submodule or nested repository (mode
  160000) records only its commit, so every file below it is stamped; a tracked
  symbolic link (mode 120000) stamps what it resolves to. Paths are relative to
  the top of the repository."
  [root tree]
  (let [top (io/file (git-out root "rev-parse" "--show-toplevel"))
        prefix (str/replace (git-out root "rev-parse" "--show-prefix") #"/$" "")
        args (cond-> ["ls-tree" "-r" "-z" "--full-tree" tree]
               (not (str/blank? prefix)) (into ["--" prefix]))
        entries (parse-ls-tree (apply git/git root args))]
    (vec (for [[mode path] entries
               :let [f (io/file top path)]
               :when (or (= mode "160000") (= mode "120000"))]
           (if (= mode "160000")
             ["repo" path (tree-stamp top f false)]
             ["link" path (target-stamp top f)])))))

(defn classpath-digest
  "A sha-256 over the classpath entries in order: each entry's absolute path,
  and what is in it. A jar or other file contributes its size and
  last-modified. A directory outside `root` contributes every file below it
  (path, size, last-modified, sorted, without .git and .cpcache); a directory
  inside `root` only the files git ignores there, which the tree id cannot
  see."
  [root entries]
  (let [root-file (.getCanonicalFile (io/file root))
        root-path (.toPath root-file)]
    (sha256
     (pr-str
      (for [entry entries
            :let [f (.getCanonicalFile (io/file entry))]
            :when (.exists f)]
        (cond
          (.isDirectory f)
          (let [inside? (.startsWith (.toPath f) root-path)]
            ["dir" (str f) (tree-stamp root-file f inside?)])
          :else
          ["file" (str f) (.length f) (.lastModified f)]))))))

(defn jvm-arguments
  "The input arguments of the running JVM, sorted, without the basis clojure
  puts on the command line: what the test run depends on that a project file
  does not say."
  []
  (->> (.getInputArguments (ManagementFactory/getRuntimeMXBean))
       (remove #(str/starts-with? % "-Dclojure.basis="))
       sort
       vec))

(defn state
  "The state of the project in `root` now. `settings` is murmuration.run/settings
  (its :aliases and :tags are used); read from murmuration.edn when absent.
  `classpath` is the list of classpath entries of the test run, for what is
  outside the git tree. :tags is a sorted vector of strings, [] when the
  project has none, so a recorded baseline always holds one."
  ([root] (state root nil []))
  ([root settings] (state root settings []))
  ([root settings classpath]
   (let [tree (current-tree root)
         tags (:tags (if (and (map? settings) (contains? settings :tags))
                       settings
                       (or (read-edn root "murmuration.edn") settings)))]
     {:tree tree
      :aliases (aliases-of root settings)
      :tags (vec (sort (distinct (map str (or tags [])))))
      :java (System/getProperty "java.version")
      :jvm (jvm-arguments)
      :murmuration (version)
      :classpath (classpath-digest root classpath)
      :links (sha256 (pr-str (outside-git-stamps root tree)))})))

(defn differing-keys
  "The keys on which a recorded state and the current one disagree, :tree
  excepted, sorted."
  [recorded now]
  (vec (sort (for [k (distinct (concat (keys recorded) (keys now)))
                   :when (not= k :tree)
                   :when (not= (get recorded k) (get now k))]
               k))))

(defn usable?
  "May a recorded state be compared with the current one? Everything the result
  depends on must agree: the test aliases, the Java version, the JVM's own
  arguments, the murmuration version, the classpath around the project, and
  what the tree id cannot see (nested repositories and symlink targets). The
  tree is what changes from run to run and is not compared."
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
