(ns murmuration.dialect-test
  "Every dialect keeps one specification and one set of laws. The runtimes that
  are installed here are started too; one that is not prints a line."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [murmuration.adapter.dialect-project :as dialect-project]
            [murmuration.adapter.dialects :as dialects]
            [murmuration.conformance :as conformance]
            [murmuration.dialect :as dialect]
            [murmuration.language :as language]
            [murmuration.run :as run])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util StringTokenizer)))

;; ---------------------------------------------------------------- the laws

(deftest every-adapter-is-a-language
  (doseq [[id adapter] run/adapters]
    (is (nil? (language/problems language/Adapter (force adapter))) id))
  (doseq [[id dialect] dialects/all]
    (is (nil? (language/problems dialect/Dialect dialect)) id)
    (is (nil? (language/problems language/Adapter (dialect-project/adapter dialect))) id)))

(deftest every-dialect-keeps-the-laws-of-a-plan
  (doseq [[id dialect] dialects/all]
    (is (= [] (conformance/violations dialect)) id)))

(defn- installed?
  "Are all these programs on the PATH? Says which one is not."
  [id programs]
  (let [on-path? (fn [program]
                   (some #(.canExecute (io/file % program))
                         (enumeration-seq (StringTokenizer. (System/getenv "PATH") File/pathSeparator))))]
    (if-let [missing (first (remove on-path? programs))]
      (println (str "dialect-test: no " missing " here, the runtime of " id " is not tried"))
      true)))

(defn- quietly
  "The value of `f`, which prints nothing unless that value is not []."
  [f]
  (let [out (java.io.StringWriter.)
        found (binding [*out* out *err* out] (f))]
    (when (not= [] found) (println (str out)))
    found))

(deftest the-runtimes-keep-the-laws-of-a-run
  (doseq [[id programs] {:bb ["bb"] :cljw ["cljw"] :cljs ["node"] :lpy ["basilisp"] :cljrs ["cljrs"]}
          :when (installed? id programs)]
    (is (= [] (quietly #(conformance/violations (dialects/all id) {:run? true}))) id)))

(defn- ert-text [{:keys [ns subject check]}]
  (str "(ns " ns "\n  (:require [ert] [" subject " :as s]))\n\n"
       "(ert-deftest " (str/replace ns "." "-") "-holds nil (should " check "))\n"))

(deftest clojure-elisp-keeps-the-laws-of-a-run
  (testing "its tests are written with ERT"
    (is (= [] (conformance/violations dialects/clojure-elisp {:test-text ert-text}))))
  (when (installed? :cljel ["clel" "emacs"])
    (if-let [path (System/getenv "CLEL_LOAD_PATH")]
      (is (= [] (quietly #(conformance/violations dialects/clojure-elisp
                                                  {:run? true :test-text ert-text
                                                   :settings {:load-path [path]}}))))
      (println "dialect-test: CLEL_LOAD_PATH does not name the directory of the Emacs Lisp that clel needs, the runtime of :cljel is not tried"))))

;; ---------------------------------------------------------------- the laws find something

(defn- laws [dialect]
  (let [out (java.io.StringWriter.)]
    (binding [*out* out]
      (set (map :law (conformance/violations dialect {:run? true}))))))

(def ^:private plain
  "A dialect whose tests are not run at all: its :run-tests says what it likes."
  {:id :plain
   :syntax {".cljc" [#{:plain}]}
   :layout {:paths ["src"] :test-paths ["test"]}})

(defn- failing? [root]
  (or (str/includes? (slurp (io/file root "src/shop/cljc/price.cljc")) "(* 3 x)")
      (.isFile (io/file root "test/shop/cljc/unloadable_test.cljc"))))

(deftest a-dialect-that-breaks-a-law-is-found
  (testing "the honest one"
    (is (= #{} (laws (assoc plain :run-tests (fn [{:keys [root names]}]
                                               {:ok? (not (failing? root)) :ran names}))))))
  (are [run-tests found] (= found (laws (assoc plain :run-tests run-tests)))
    ;; green whatever happens
    (fn [{:keys [names]}] {:ok? true :ran names})
    #{:unloadable :red}
    ;; green, and silent about what ran
    (fn [_] {:ok? true})
    #{:features :green}
    ;; one of them did not run
    (fn [{:keys [root names]}] {:ok? (not (failing? root)) :ran (rest names)})
    #{:features :green}

    ["false"] #{:features :green}
    ["true"] #{:unloadable :red}
    ["a-program-that-is-not-there"] #{:features :green})
  (testing "a branch that the analysis does not follow"
    (is (= [:no-miss]
           (map :law (conformance/violations
                      plain {:test-text #(str/replace (conformance/clojure-test-text %)
                                                      "(s/total 2)" "#?(:clj (s/total 2) :default 4)")})))))
  (testing "and a map that is no dialect"
    (is (= [:specification] (map :law (conformance/violations (dissoc plain :syntax)))))
    (is (= [:specification] (map :law (conformance/violations (assoc plain :run-test ["x"])))))))

;; ---------------------------------------------------------------- names of the host

(defn- project!
  "A committed project in a new directory."
  [files]
  (let [root (.toFile (Files/createTempDirectory "murmuration-dialect-test" (make-array FileAttribute 0)))
        git! (fn [& args]
               (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root) "-c" "user.name=t"
                                               "-c" "user.email=t@example.invalid"
                                               "-c" "commit.gpgsign=false" args)]
                 (when-not (zero? exit) (throw (ex-info err {:args args})))))]
    (doseq [[path text] files
            :let [f (io/file root path)]]
      (io/make-parents f)
      (spit f text))
    (git! "init" "-q")
    (git! "add" ".")
    (git! "commit" "-q" "-m" "first")
    root))

(defn- moved-by-everything?
  "Is a test with these requires and this body selected by a change that it has
  no path to? `requires` is the inside of the ns form after the name."
  [dialect extension requires body]
  (let [root (project! {(str "src/a/other" extension) "(ns a.other)\n(defn g [x] x)\n"
                        (str "test/a/one_test" extension) (str "(ns a.one-test " requires ")\n" body "\n")})
        adapter (dialect-project/adapter (assoc dialect :classpath (constantly [])))]
    (spit (io/file root (str "src/a/other" extension)) "(ns a.other)\n(defn g [x] [x])\n")
    (= '[a.one-test]
       (map :ns (:run (run/plan {:root root :since "HEAD" :classpath [] :adapter adapter}))))))

(deftest the-names-of-the-host
  (testing "what reads files, starts programs or evaluates code moves with every change"
    (are [dialect extension requires body] (moved-by-everything? dialect extension requires body)
      dialects/babashka ".bb" "(:require [babashka.fs :as fs])" "(def x (fs/list-dir \".\"))"
      dialects/babashka ".clj" "(:require [babashka.process :refer [shell]])" "(def x (shell \"ls\"))"
      dialects/babashka ".clj" "" "(def x (slurp \"data.edn\"))"
      dialects/clojure-wasm ".cljw" "(:require [clojure.java.shell :as sh])" "(def x (sh/sh \"ls\"))"
      dialects/clojurescript ".cljs" "(:require [\"fs\" :as fs])" "(def x (fs/readFileSync \"a\"))"
      dialects/clojurescript ".cljs" "(:require [\"node:child_process\" :refer [execSync]])" "(def x (execSync \"ls\"))"
      dialects/clojurescript ".cljs" "" "(def x (js/require \"fs\"))"
      dialects/clojurescript ".cljc" "" "(def x #?(:node 1 :cljs 2))"
      dialects/basilisp ".lpy" "(:import os)" "(def x (os/listdir \".\"))"
      dialects/basilisp ".lpy" "(:import [pathlib :as pl])" "(def x (pl/Path \".\"))"
      dialects/basilisp ".lpy" "" "(def x (python/open \"a\"))"
      dialects/basilisp ".lpy" "(:require [basilisp.io :as bio])" "(def x (bio/reader \"a\"))"
      dialects/basilisp ".cljc" "" "(def x #?(:lpy311+ 1 :lpy 2))"
      dialects/clojurust ".cljrs" "" "(def x (slurp \"a\"))"
      dialects/clojure-elisp ".cljel" "" "(def x (insert-file-contents \"a\"))"
      dialects/clojure-native ".jank" "" "(def x (cpp/fopen \"a\"))"
      dialects/clojure-clr ".cljr" "" "(def x (System.IO.File/ReadAllText \"a\"))"
      dialects/clojure-dart ".cljd" "(:require [\"dart:io\" :as io])" "(def x (io/File. \"a\"))"))
  (testing "and what does none of this does not"
    (are [dialect extension requires body] (not (moved-by-everything? dialect extension requires body))
      dialects/babashka ".bb" "(:require [clojure.string :as str])" "(def x (str/trim \" a\"))"
      dialects/clojurescript ".cljs" "(:require [\"react\" :as react])" "(def x (js/parseInt \"1\"))"
      dialects/clojurescript ".cljc" "" "(def x #?(:clj 1 :cljs 2))"
      dialects/basilisp ".lpy" "(:import [math :as m])" "(def x (python/len [1]))"
      dialects/basilisp ".cljc" "" "(def x #?(:clj (slurp \"a\") :lpy 2))"
      dialects/clojurust ".cljc" "" "(def x #?(:clj (slurp \"a\") :rust 2))"
      dialects/clojure-elisp ".cljel" "(:require [ert])" "(ert-deftest a-one-test nil (should (equal 1 (car (list 1)))))"
      dialects/clojure-clr ".cljr" "" "(def x (Math/Abs 1))"
      dialects/clojure-dart ".cljd" "(:require [\"dart:math\" :as math])" "(def x (math/max 1 2))")))

;; ---------------------------------------------------------------- settings

(defn- settings-of
  "Where the adapter of a project with these files looks."
  [files]
  (let [root (project! files)]
    (.mkdirs (io/file root "test"))
    (select-keys (run/settings root) [:paths :test-paths :aliases])))

(deftest where-the-files-are
  (are [files found] (= found (settings-of files))
    ;; the tasks of a bb.edn hold code
    {"bb.edn" "{:paths [\"src\" \"bb\" \"test\"] :tasks {x (some #(= % 'a) @y)}}"}
    {:paths ["src" "bb"] :test-paths ["test"]}

    {"bb.edn" "{}"}
    {:paths ["src"] :test-paths ["test"]}

    {"cljrs.edn" "{:name \"media\" :paths [\"src/cljrs\"] :test-paths [\"test\"]}"}
    {:paths ["src/cljrs"] :test-paths ["test"]}

    {"deps-clr.edn" "{:paths [\"src/main\"] :aliases {:test {:extra-paths [\"test\"]}}}"}
    {:paths ["src/main"] :test-paths ["test"] :aliases [:test]}

    {"murmuration.edn" "{:language :cljs}" "shadow-cljs.edn" "{:source-paths [\"src/main\" \"test\"]}"}
    {:paths ["src/main"] :test-paths ["test"]}

    {"murmuration.edn" "{:language :cljs :aliases [:dev]}"
     "deps.edn" "{:aliases {:dev {:extra-paths [\"dev\" \"test\"]}}}"}
    {:paths ["src"] :test-paths ["dev" "test"] :aliases [:dev]}

    {"murmuration.edn" "{:language :lpy :paths [\"lib\"]}"}
    {:paths ["lib"] :test-paths ["test"]}))

(defn- line-of
  "The line of the exception that `f` throws."
  [f]
  (try (f) nil (catch Exception e (ex-message e))))

(deftest what-is-wrong-is-one-line
  (are [files line] (str/includes? (str (line-of #(settings-of files))) line)
    {"murmuration.edn" "{:language :cobol}"}
    "no adapter for language :cobol; known: :bb, :cljd, :cljel"

    {"murmuration.edn" "{:language :lpy :test-paths [\"spec\"]}"}
    "no test directory: spec; name it with :test-paths in murmuration.edn"

    {"murmuration.edn" "{:language :lpy :test-paths [\"../test\"]}"}
    "the layout of :lpy does not keep its specification"

    {"murmuration.edn" "{:language :cljn :run-tests [\"lein\" :test]}"}
    ":run-tests of murmuration.edn does not keep its specification"

    {"murmuration.edn" "{:language {:id :mine}}"}
    "the dialect does not keep its specification"))

(deftest the-words-of-a-command
  (are [command words] (= words (dialect/words command '[a.b-test c-test] ["test/a/b.clj" "test/c.clj"]))
    ["lein" "test" :names]          ["lein" "test" 'a.b-test 'c-test]
    ["run" :files "-q"]             ["run" "test/a/b.clj" "test/c.clj" "-q"]
    ["cljr" "-M:test" ["-n" :name]] ["cljr" "-M:test" "-n" 'a.b-test "-n" 'c-test]
    ["make" "test"]                 ["make" "test"]))

;; ---------------------------------------------------------------- a dialect of one's own

(def mine
  "A dialect that murmuration has never heard of."
  {:id :mine
   :syntax {".mine" [#{:mine}]}
   :layout {:paths ["src"] :test-paths ["test"]}
   :run-tests ["test" "-f" :files]})

(defn- mine-project [language more]
  (project! {"murmuration.edn" (pr-str (merge {:language language} more))
             "src/a/core.mine" "(ns a.core)\n(defn f [x] #?(:mine (inc x)))\n"
             "src/a/other.mine" "(ns a.other)\n(defn g [x] x)\n"
             "test/a/core_test.mine" "(ns a.core-test (:require [a.core :as c]))\n(def x (c/f 1))\n"
             "test/a/other_test.mine" "(ns a.other-test (:require [a.other :as o]))\n(def x (o/g 1))\n"}))

(defn- execute
  "The exit code of a run in `root` and the lines it prints."
  [root opts]
  (let [out (java.io.StringWriter.)
        code (binding [*out* out] (run/execute opts root))]
    [code (str/split-lines (str out))]))

(deftest a-dialect-of-ones-own
  (doseq [language [mine `mine]]
    (let [root (mine-project language {})]
      (spit (io/file root "src/a/core.mine") "(ns a.core)\n(defn f [x] #?(:mine (+ 1 x)))\n")
      (is (= [0 ["1 changed file, 1 test namespace to run, 1 skipped"
                 "  a.core-test <- x <- a.core/f"]]
             (execute root {})))
      (is (= :mine (:language (run/plan {:root root :since "HEAD" :classpath []}))))))
  (testing "the command of the project wins, and its exit code is the answer"
    (are [command code] (= code (let [root (mine-project mine {:run-tests command})]
                                  (spit (io/file root "src/a/core.mine") "(ns a.core)\n(defn f [x] x)\n")
                                  (first (execute root {}))))
      ["true"] 0
      ["false"] 1)))

(deftest a-dialect-that-has-no-run-yet
  (let [root (project! {"murmuration.edn" "{:language :jank}"
                        "src/a/core.jank" "(ns a.core)\n(defn f [x] (inc x))\n"
                        "test/a/core_test.jank" "(ns a.core-test (:require [a.core :as c]))\n(def x (c/f 1))\n"})]
    (spit (io/file root "src/a/core.jank") "(ns a.core)\n(defn f [x] (+ 1 x))\n")
    (testing "has a plan"
      (is (= [0 ["1 changed file, 1 test namespace to run, 0 skipped" "  a.core-test <- x <- a.core/f"]]
             (execute root {:plan? true}))))
    (testing "and says how to run it"
      (is (str/includes? (str (line-of #(execute root {})))
                         "the tests of :cljn are not run from here yet: say how with :run-tests in murmuration.edn")))
    (testing "with a command it runs"
      (spit (io/file root "murmuration.edn") "{:language :jank :run-tests [\"true\"]}")
      (is (= 0 (first (execute root {})))))))
