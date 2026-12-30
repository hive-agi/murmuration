(ns murmuration.baseline-test
  "The baseline record on a temporary git repository: what the working tree is,
  what a usable record is, and where it is kept."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline])
  (:import (java.io File)
           (java.net URLClassLoader)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.jar JarEntry JarOutputStream)))

(defn- link!
  "A symbolic link at `path` pointing at `target`, which may not exist."
  [target path]
  (Files/createSymbolicLink (.toPath (io/file path)) (.toPath (io/file target))
                            (make-array FileAttribute 0))
  path)

(defn- outside-dir! []
  (.toFile (Files/createTempDirectory "murmuration-target" (make-array FileAttribute 0))))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- repo!
  "A committed repository with `files` written to its top directory."
  [files]
  (let [top (.toFile (Files/createTempDirectory "murmuration-baseline"
                                                (make-array FileAttribute 0)))]
    (doseq [[path text] files :let [f (io/file top path)]]
      (io/make-parents f)
      (spit f text))
    (git! top "init" "-q")
    (git! top "add" ".")
    (git! top "commit" "-q" "-m" "first")
    top))

(def files
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]} :build {:v 1}}}"
   "murmuration.edn" "{:aside [\"VERSION\"]}"
   ".gitignore" "ignored.txt\n"
   "VERSION" "1"
   "modules/one/deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]}}}"
   "modules/one/src/a/core.clj" "(ns a.core)\n(defn f [x] (inc x))\n"})

(deftest current-tree-is-the-working-tree
  (let [top (repo! files)
        root (io/file top "modules/one")
        tree (baseline/current-tree root)]
    (testing "a tree id git knows"
      (is (re-matches #"[0-9a-f]{40,64}" tree))
      (is (zero? (:exit (shell/sh "git" "-C" (str top) "cat-file" "-e" (str tree "^{tree}"))))))
    (testing "the committed state gives HEAD's tree"
      (is (= (str/trim (:out (shell/sh "git" "-C" (str root) "rev-parse" "HEAD^{tree}")))
             tree)))
    (testing "an untracked file is in the tree, an ignored one is not"
      (spit (io/file root "src/a/new.clj") "(ns a.new)\n")
      (spit (io/file root "ignored.txt") "ignored\n")
      (let [after (baseline/current-tree root)
            listed (:out (shell/sh "git" "-C" (str top) "ls-tree" "-r" "--name-only" after))
            names (set (str/split-lines listed))]
        (is (not= tree after))
        (is (= #{"deps.edn" "murmuration.edn" ".gitignore" "VERSION"
                "modules/one/deps.edn" "modules/one/src/a/core.clj"
                "modules/one/src/a/new.clj"}
               names))))))

(deftest current-tree-sees-an-edit-of-the-same-size-in-the-same-second
  (let [top (repo! files)
        version (io/file top "VERSION")
        index (io/file top ".git" "index")
        second-of-both 1700000000000
        write! (fn [text]
                 (spit version text)
                 (.setLastModified version second-of-both))]
    ;; the time of the last change of the inode cannot be set
    (git! top "config" "core.trustctime" "false")
    (write! "2")
    (git! top "add" "VERSION")
    (.setLastModified index second-of-both)
    (let [before (baseline/current-tree top)]
      (write! "3")
      (let [after (baseline/current-tree top)]
        (is (not= before after))
        (is (= "3" (:out (shell/sh "git" "-C" (str top) "show" (str after ":VERSION")))))))))

(deftest the-users-index-head-and-stash-stay
  (let [top (repo! files)
        root (io/file top "modules/one")
        index (io/file top ".git" "index")
        before (slurp index)
        head-before (slurp (io/file top ".git" "HEAD"))
        _ (spit (io/file root "src/a/new.clj") "(ns a.new)\n")
        _ (baseline/current-tree root)]
    (is (= before (slurp index)) "the index file is not rewritten")
    (is (= head-before (slurp (io/file top ".git" "HEAD"))))
    (is (= "?? modules/one/src/a/new.clj\n"
           (:out (shell/sh "git" "-C" (str top) "status" "--porcelain"))))
    (is (= "" (:out (shell/sh "git" "-C" (str top) "stash" "list"))))))

(deftest the-record-is-usable-when-what-it-depends-on-agrees
  (let [root (io/file (repo! files) ".")
        s (baseline/state root {:aliases [:test]})]
    (is (= #{:tree :aliases :tags :java :jvm :murmuration :classpath :links} (set (keys s))))
    (is (= [:test] (:aliases s)))
    (is (= [] (:tags s)) "no tags recorded is []")
    (is (= ["a" "b"] (:tags (baseline/state root {:aliases [:test] :tags ["b" "a"]}))))
    (is (string? (:tree s)))
    (is (string? (:murmuration s)))
    (is (baseline/usable? s s))
    (is (baseline/usable? s (assoc s :tree "0000000000000000000000000000000000000000"))
        "the tree is not compared: it is what changed")
    (is (not (baseline/usable? s (assoc s :aliases [:test :other]))))
    (is (not (baseline/usable? s (assoc s :java "0"))))
    (is (not (baseline/usable? s (assoc s :jvm ["-Xmx1g"]))))
    (is (not (baseline/usable? s (assoc s :murmuration "other"))))
    (is (not (baseline/usable? nil s)))
    (is (not (baseline/usable? (dissoc s :tree) s)))))

(deftest state-reads-the-aliases-of-the-project
  (let [root (io/file (repo! files) ".")]
    (is (= [:test] (:aliases (baseline/state root))))
    (is (= [:test :build] (:aliases (baseline/state root {:aliases [:test :build]}))))
    (testing "the java version is the running one"
      (is (= (System/getProperty "java.version") (:java (baseline/state root)))))
    (testing "the jvm's own input arguments, without the basis, sorted"
      (let [args (:jvm (baseline/state root))
            raw (vec (.getInputArguments (java.lang.management.ManagementFactory/getRuntimeMXBean)))
            expected (vec (sort (remove #(str/starts-with? % "-Dclojure.basis=") raw)))]
        (is (vector? args))
        (is (= (sort args) args))
        (is (not-any? #(str/starts-with? % "-Dclojure.basis=") args))
        (is (= expected args))))
    (testing "the murmuration version is known from the checkout"
      (is (not= "unknown" (:murmuration (baseline/state root)))))))

(deftest the-version-of-a-jar-is-that-of-its-pom
  (let [jar (File/createTempFile "murmuration" ".jar")
        lib (:lib (edn/read-string (slurp "version.edn")))
        thread (Thread/currentThread)
        before (.getContextClassLoader thread)]
    (with-open [out (JarOutputStream. (io/output-stream jar))]
      (doseq [[path text] {"murmuration/adapter/baseline.clj" ""
                           (str "META-INF/maven/" lib "/pom.properties")
                           "groupId=x\nartifactId=y\nversion=9.8.7\n"}]
        (.putNextEntry out (JarEntry. ^String path))
        (.write out (.getBytes ^String text "UTF-8"))))
    (try
      (with-open [loader (URLClassLoader. (into-array [(.toURL (.toURI jar))]) nil)]
        (.setContextClassLoader thread loader)
        (is (= "9.8.7" (baseline/version))))
      (finally
        (.setContextClassLoader thread before)
        (.delete jar)))))

(deftest save-and-load-in-git-dir-one-entry-per-project
  (let [top (repo! files)
        root (io/file top "modules/one")
        other (io/file top "modules/two")
        _ (doseq [r [root other]]
            (io/make-parents (io/file r "deps.edn"))
            (spit (io/file r "deps.edn") "{:paths [\"src\"]}"))
        _ (git! top "add" ".")
        _ (git! top "commit" "-q" "-m" "two")
        s (baseline/state root {:aliases [:test]})]
    (is (= (io/file top ".git" "murmuration" "baseline.edn")
           (baseline/record-file root)))
    (is (nil? (baseline/load root)) "no record yet")
    (baseline/save! root s)
    (baseline/save! other (assoc s :tree "deadbeef"))
    (is (= s (baseline/load root)))
    (is (not (str/includes? (:out (shell/sh "git" "-C" (str top) "status" "--porcelain"))
                            "murmuration"))
        "the record is outside the working tree")
    (testing "a tree git no longer has is read as no record"
      (let [f (baseline/record-file root)
            data (slurp f)]
        (spit f (str/replace data (:tree s)
                             "1111111111111111111111111111111111111111"))
        (is (nil? (baseline/load root)))))))

(deftest state-sees-the-classpath
  (testing "a changed file in an outside classpath directory makes the record unusable"
    (let [root (io/file (repo! files) ".")
          outside (.toFile (Files/createTempDirectory "murmuration-lib"
                                                      (make-array FileAttribute 0)))
          dep (io/file outside "src/dep.clj")]
      (io/make-parents dep)
      (spit dep "(ns dep)\n")
      (let [s1 (baseline/state root {:aliases [:test]} [outside])
            s2 (baseline/state root {:aliases [:test]} [outside])
            _ (.setLastModified dep (+ (.lastModified dep) 2000))
            _ (spit dep "(ns dep)\n(defn x [] 1)\n")
            s3 (baseline/state root {:aliases [:test]} [outside])]
        (is (string? (:classpath s1)))
        (is (= (:classpath s1) (:classpath s2)))
        (is (baseline/usable? s1 s2))
        (is (not= (:classpath s1) (:classpath s3)))
        (is (not (baseline/usable? s1 s3))))))
  (testing "a changed ignored file in a classpath directory inside the root"
    (let [top (repo! files)
          root (io/file top ".")
          ignored (io/file root "ignored.txt")
          _ (spit ignored "one\n")
          s1 (baseline/state root {:aliases [:test]} [root])
          _ (spit ignored "two\n")
          s2 (baseline/state root {:aliases [:test]} [root])]
      (is (not= (:classpath s1) (:classpath s2)))
      (is (not (baseline/usable? s1 s2)))
      (testing "and one that is deleted"
        (io/delete-file ignored)
        (is (not (baseline/usable? s2 (baseline/state root {:aliases [:test]} [root]))))))))

(deftest state-sees-a-nested-repository
  (testing "an edit inside a nested repository changes the record"
    (let [top (repo! files)
          root (io/file top "modules/one")
          dep (io/file root "vendor/dep")
          _ (io/make-parents (io/file dep "lib.clj"))
          _ (spit (io/file dep "lib.clj") "(ns dep)\n")
          _ (git! dep "init" "-q")
          _ (git! dep "add" "lib.clj")
          _ (git! dep "commit" "-q" "-m" "dep")
          _ (git! top "add" "modules/one/vendor/dep")
          _ (git! top "commit" "-q" "-m" "dep")
          s1 (baseline/state root {:aliases [:test]})
          lib (io/file dep "lib.clj")
          _ (spit lib "(ns dep)\n(defn f [] 1)\n")
          _ (.setLastModified lib (+ (.lastModified lib) 2000))
          s2 (baseline/state root {:aliases [:test]})]
      (is (= (:tree s1) (:tree s2))
          "the outer tree records only the nested repository's commit")
      (is (not= (:links s1) (:links s2)))
      (is (not (baseline/usable? s1 s2))))))

(deftest state-sees-a-tracked-symlink-target
  (testing "a symlink to a file outside the root whose content changes"
    (let [outside (outside-dir!)
          target (io/file outside "t.txt")
          _ (spit target "one\n")
          top (repo! files)
          root (io/file top ".")
          _ (link! target (io/file root "modules/one/link-file"))
          _ (git! top "add" "modules/one/link-file")
          _ (git! top "commit" "-q" "-m" "link")
          s1 (baseline/state root {:aliases [:test]})
          _ (.setLastModified target (+ (.lastModified target) 2000))
          _ (spit target "two two\n")
          s2 (baseline/state root {:aliases [:test]})]
      (is (= (:tree s1) (:tree s2)))
      (is (not= (:links s1) (:links s2)))
      (is (not (baseline/usable? s1 s2)))))
  (testing "a symlink whose target is missing, and a link cycle, do not throw"
    (let [top (repo! files)
          root (io/file top ".")
          _ (link! "nowhere" (io/file root "modules/one/link-missing"))
          _ (link! "b" (io/file root "modules/one/a"))
          _ (link! "a" (io/file root "modules/one/b"))
          _ (git! top "add" "modules/one/link-missing" "modules/one/a" "modules/one/b")
          _ (git! top "commit" "-q" "-m" "links")
          s (baseline/state root {:aliases [:test]})]
      (is (string? (:links s)))
      (is (baseline/usable? s s)))))
