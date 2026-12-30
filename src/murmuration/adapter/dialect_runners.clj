(ns murmuration.adapter.dialect-runners
  "How the test namespaces of a dialect run in its own runtime. Each function
  here is the :run-tests of a murmuration.dialect: of {:root :settings :names
  :files}, and it answers {:ok? :ran}. Whatever stops a run before its verdict
  leaves :ok? false."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.program :as program])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- directories
  "The directories of the project that exist, source first."
  [root {:keys [paths test-paths]}]
  (filter #(.isDirectory (io/file root %)) (distinct (concat paths test-paths))))

(defn- all-or-none
  "The answer of a program whose exit code speaks for every name."
  [names ok?]
  {:ok? ok? :ran (when ok? names)})

(defn- with-temp-dir [f]
  (let [dir (.toFile (Files/createTempDirectory "murmuration-run" (make-array FileAttribute 0)))]
    (try (f dir)
         (finally (doseq [x (reverse (file-seq dir))] (io/delete-file x true))))))

;; ---------------------------------------------------------------- clojure.test

(defn- test-program
  "Clojure text that requires the namespaces, runs them with clojure.test and
  prints `mark` and the number of failures and errors, then calls `exit`, the
  name of the host's way to end the process, when there is one. A namespace that
  does not load, or a test that ends the process, leaves no mark."
  [mark names exit]
  (let [quoted (str/join " " (map #(str "'" %) names))]
    (str "(require 'clojure.test " quoted ")"
         " (let [r (clojure.test/run-tests " quoted ")"
         " bad (+ (:fail r) (:error r))]"
         " (println) (println \"" mark "\" bad)"
         (when exit (str " (flush) (" exit " (if (zero? bad) 0 1))"))
         ")")))

(defn clojure-test
  "A runner for a runtime that has clojure.test and evaluates a text. `argv` is
  a function of the colon-separated directories, the settings and the text to
  the words of the command; `exit` names the function that ends the process,
  System/exit unless the host has another one or, with nil, none. The mark
  decides, so the exit code need not know about failures."
  ([argv] (clojure-test argv "System/exit"))
  ([argv exit]
   (fn [{:keys [root settings names]}]
     (let [mark (program/mark)
           {:keys [exit marked]}
           (program/verdict {:root root :mark mark
                             :argv (argv (str/join ":" (directories root settings)) settings
                                         (test-program mark names exit))})]
       (all-or-none names (and (zero? exit) (= ["0"] marked)))))))

(def babashka
  "In the project's directory, so its bb.edn applies."
  (clojure-test
   (fn [path _settings text]
     ["bb" "-e" (str "(require 'babashka.classpath)"
                     " (babashka.classpath/add-classpath \"" path "\") " text)])))

(def clojure-wasm
  (clojure-test
   (fn [path {:keys [aliases]} text]
     (concat ["cljw"]
             (when (seq aliases) [(str "-A" (str/join aliases))])
             ["-cp" path "-e" text]))))

(def clojure-clr
  "`cljr` takes the directories from the project's deps-clr.edn or deps.edn. The
  alias of the tests often has :main-opts of its own, which -A uses too; those of
  the last alias replace them."
  (clojure-test
   (fn [_path {:keys [aliases]} text]
     ["cljr" "-Sdeps" "{:aliases {:murmuration {:main-opts [\"-e\"]}}}"
      (str "-M" (str/join (concat aliases [:murmuration]))) text])
   "System.Environment/Exit"))

(defn clojure-native
  "A runner that starts `program`, jank or cljn. It evaluates files only, and
  its exit code is 0 also when a test fails. A project with a project.clj has its
  dependencies there, so Leiningen runs its tests."
  [program]
  (fn [{:keys [root names] :as seam}]
    (if (.isFile (io/file root "project.clj"))
      (all-or-none names (zero? (:exit (program/verdict {:root root :argv (concat ["lein" "test"] names)}))))
      (with-temp-dir
        (fn [dir]
          (let [file (str (io/file dir "run.jank"))
                run (clojure-test (fn [path _settings text]
                                    (spit file text)
                                    [program "--module-path" path "run" file])
                                  nil)]
            (run seam)))))))

;; ---------------------------------------------------------------- ClojureDart

(defn clojure-dart
  "`cljd.build test` compiles the namespaces and hands them to `dart test`,
  which would also run what earlier runs compiled: the paths name those of now.
  The alias :cljd is the one that ClojureDart's own documents use."
  [{:keys [root settings names]}]
  (all-or-none
   names
   (zero? (:exit (program/verdict
                  {:root root
                   :argv (concat ["clojure" (str "-M" (str/join (concat (remove #{:cljd} (:aliases settings)) [:cljd])))
                                  "test"]
                                 names
                                 ["--"]
                                 (map #(str "test/cljd-out/" (str/replace % "." "/") "_test.dart") names))})))))

;; ---------------------------------------------------------------- Basilisp

(defn- basilisp-test-file?
  "Does Basilisp's pytest plugin take this file? It reads no tests in others."
  [path]
  (let [file (subs path (inc (or (str/last-index-of path "/") -1)))
        stem (subs file 0 (str/last-index-of file "."))]
    (or (str/starts-with? stem "test_") (str/ends-with? stem "_test"))))

(defn basilisp
  "`basilisp test` on the files. pytest's exit code is 0 when every file was
  read and every test passed, and 5 when they hold no test."
  [{:keys [root settings names files]}]
  (let [files (filter basilisp-test-file? files)]
    (all-or-none
     names
     (or (empty? files)
         (contains? #{0 5}
                    (:exit (program/verdict
                            {:root root
                             :argv (concat ["basilisp" "test"]
                                           (mapcat #(vector "-p" %) (directories root settings))
                                           files)})))))))

;; ---------------------------------------------------------------- clojurust

(defn clojurust
  "`cljrs test` exits with 0 only when every namespace loaded and passed."
  [{:keys [root settings names]}]
  (all-or-none
   names
   (zero? (:exit (program/verdict
                  {:root root
                   :argv (concat ["cljrs" "test"]
                                 (mapcat #(vector "--src-path" %) (directories root settings))
                                 names)})))))

;; ---------------------------------------------------------------- ClojureElisp

(defn- elisp-name
  "The feature that the namespace or the compiled file `x` provides."
  [x]
  (reduce #(str/replace %1 %2 "-") (str x) ["." "/" "_"]))

(defn- flatten!
  "Give each compiled file the name of its feature, which is where Emacs looks
  for it: some versions of `clel` write shop/price_test.el and others
  shop-price-test.el."
  [out flat]
  (let [out (.toPath (io/file out))]
    (doseq [f (file-seq (.toFile out))
            :let [path (str (.relativize out (.toPath f)))]
            :when (str/ends-with? path ".el")]
      (io/copy f (io/file flat (str (elisp-name (subs path 0 (- (count path) 3))) ".el"))))))

(defn clojure-elisp
  "Compile the project with `clel`, then run the ERT tests of the namespaces in
  a batch Emacs. :load-path in murmuration.edn names the directories of the
  Emacs Lisp they need, the runtime of ClojureElisp among them."
  [{:keys [root settings names]}]
  (with-temp-dir
    (fn [dir]
      (let [[out flat] (map #(doto (io/file dir %) .mkdir) ["out" "flat"])
            compiled? (every? #(zero? (:exit (program/verdict {:root root :argv ["clel" "compile" % "-o" (str out)]})))
                              (directories root settings))]
        (flatten! out flat)
        (all-or-none
         names
         (and compiled?
              (zero? (:exit (program/verdict
                             {:root root
                              :argv (concat ["emacs" "-Q" "--batch"]
                                            (mapcat #(vector "-L" %) (:load-path settings))
                                            ["-L" (str flat) "-l" "ert"]
                                            (mapcat #(vector "-l" (elisp-name %)) names)
                                            ["-f" "ert-run-tests-batch-and-exit"])})))))))))
