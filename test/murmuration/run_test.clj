(ns murmuration.run-test
  "The whole way on a git repository in a temp dir: edit, plan."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.last-run :as last-run]
            [murmuration.run :as run]
            [murmuration.edges :as edges])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def files
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]} :build {:v 1}}}"
   "murmuration.edn" "{:aside [\"VERSION\"]}"
   "VERSION" "1"
   "data.edn" "{}"
   "src/a/core.clj" "(ns a.core)\n(defn f [x] (inc x))\n"
   "src/a/other.clj" "(ns a.other)\n(defn g [x] x)\n"
   "test/a/core_test.clj" "(ns a.core-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (c/f 1))))\n"
   "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (o/g 1))))\n"})

(defn- write! [root files]
  (doseq [[path text] files :let [f (io/file root path)]]
    (io/make-parents f)
    (spit f text)))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- plan-after
  "The plan once `edit` is written over a committed project, which is the
  directory `below` of its repository."
  [below edit]
  (let [top (.toFile (Files/createTempDirectory "murmuration-run" (make-array FileAttribute 0)))
        root (io/file top below)]
    (write! root files)
    (git! top "init" "-q")
    (git! top "add" ".")
    (git! top "commit" "-q" "-m" "first")
    (write! root edit)
    (run/plan {:root root :since "HEAD" :classpath []})))

(defn- plain-graph
  "A graph of plain text files: a subject per file, id plain:<path without
  .txt>; a test file whose text names a source module uses it."
  [root]
  (let [root-path (.toPath (io/file root))
        files (sort (for [d ["src" "test"]
                          f (file-seq (io/file root d))
                          :when (.isFile f)]
                      [(str (.relativize root-path (.toPath f))) (slurp f)]))
        texts (into {} files)
        mod (fn [path] (str/replace path #"\.txt$" ""))
        src (filter #(str/starts-with? (first %) "src/") files)
        tst (filter #(str/starts-with? (first %) "test/") files)]
    {:format-version 1
     :lang "plain"
     :subjects (vec (for [[path _] files]
                      (let [m (mod path)
                            test? (str/starts-with? m "test/")]
                        {:id (str (when test? "test:") "plain:" m)
                         :kind (if test? :test :module)
                         :lang "plain"
                         :module m
                         :interface-hash (str "i:" m)
                         :body-hash (str "b:" (hash (get texts path)))})))
     :tests (mapv #(str "test:plain:" (mod (first %))) tst)
     :edges (vec (for [[tp ttext] tst
                       [sp _] src
                       :when (str/includes? ttext (mod sp))]
                   (edges/edge (str "test:plain:" (mod tp))
                               (str "plain:" (mod sp)) :uses)))}))

(defn- plain-adapter
  "A tiny adapter whose language is plain text files; it shares nothing with
  Clojure, so a plan through it shows that plan needs nothing from Clojure."
  [{:keys [unchanged?]}]
  {:settings (fn [_root edn] {:aside (or (:aside edn) [])})
   :dirs (fn [_settings] ["src" "test"])
   :prepare (fn [_] {})
   :analyze (fn [{:keys [root]}] (plain-graph root))
   :source? (fn [p] (str/ends-with? p ".txt"))
   :unchanged? (or unchanged? (fn [_ _ _ _] false))
   :test-name (fn [s] (symbol (:module s)))
   :run-tests (fn [_] true)})

(deftest only-what-the-change-reaches
  (doseq [below ["." "modules/one"]]
    (testing below
      (let [edit {"src/a/core.clj" "(ns a.core)\n(defn f [x] (+ 1 x))\n"}
            {:keys [run skip all?]} (plan-after below edit)]
        (is (= '[{:ns a.core-test
                  :why ["test:clojure:a.core-test" "clojure:a.core-test/t" "clojure:a.core/f"]}]
               run))
        (is (= '[a.other-test] skip))
        (is (nil? all?))))))

(deftest the-plan-reads-short
  (testing "ids keep their language in the data and lose it in the lines"
    (let [found (plan-after "." {"src/a/core.clj" "(ns a.core)\n(defn f [x] (+ 1 x))\n"})]
      (is (= '[{:ns a.core-test
                :why ["test:clojure:a.core-test" "clojure:a.core-test/t" "clojure:a.core/f"]}]
             (:run found)))
      (is (= ["1 changed file, 1 test namespace to run, 1 skipped"
              "  a.core-test <- t <- a.core/f"]
             (run/lines found)))))
  (testing "nothing changed"
    (is (= ["0 changed files, 0 test namespaces to run, 2 skipped"]
           (run/lines (plan-after "." {})))))
  (testing "a change that selects everything names its reason and no path"
    (let [found (plan-after "." {"data.edn" "{:a 1}"})]
      (is (= ["1 changed file, 2 test namespaces to run, 0 skipped"
              "everything runs: change marked affects-all data.edn"
              "  a.core-test"
              "  a.other-test"]
             (run/lines found))))))

(deftest subjects-of-two-languages-stay-apart
  (testing "colliding short names keep their language"
    (let [found {:changed ["a"] :skip [] :all? nil :because []
                 :run [{:ns 'a.core-test
                        :why ["test:clojure:a.core-test" "clojure:a.core-test/t"
                              "clojure:shared/thing"]}
                       {:ns 'a.wire-test
                        :why ["test:python:a.wire-test" "python:a.wire-test/u"
                              "python:shared/thing"]}]}]
      (is (= ["1 changed file, 2 test namespaces to run, 0 skipped"
              "  a.core-test <- clojure:t <- clojure:shared/thing"
              "  a.wire-test <- python:u <- python:shared/thing"]
             (run/lines found)))))
  (testing "short names that do not collide still keep their language"
    (let [found {:changed ["a"] :skip [] :all? nil :because []
                 :run [{:ns 'a.core-test
                        :why ["test:clojure:a.core-test" "clojure:a.core-test/t"
                              "clojure:a.core/f"]}
                       {:ns 'a.wire-test
                        :why ["test:python:a.wire-test" "python:a.wire-test/u"
                              "python:a.wire/g"]}]}]
      (is (= ["1 changed file, 2 test namespaces to run, 0 skipped"
              "  a.core-test <- clojure:t <- clojure:a.core/f"
              "  a.wire-test <- python:u <- python:a.wire/g"]
             (run/lines found))))))

(deftest a-plan-of-one-language-drops-it
  (let [found {:changed ["a"] :skip [] :all? nil :because []
               :run [{:ns 'a.core-test
                      :why ["test:clojure:a.core-test" "clojure:a.core-test/t"
                            "clojure:a.core/f"]}]}]
    (is (= ["1 changed file, 1 test namespace to run, 0 skipped"
            "  a.core-test <- t <- a.core/f"]
           (run/lines found)))))

(deftest a-lone-own-module-reads-itself
  (testing "the only step is the test namespace's own module"
    (let [found {:changed ["a"] :skip [] :all? nil :because []
                 :run [{:ns 'a.core-test
                        :why ["test:clojure:a.core-test" "clojure:a.core-test"]}]}]
      (is (= ["1 changed file, 1 test namespace to run, 0 skipped"
              "  a.core-test <- itself"]
             (run/lines found)))))
  (testing "more steps follow, so the own module is dropped"
    (let [found {:changed ["a"] :skip [] :all? nil :because []
                 :run [{:ns 'a.core-test
                        :why ["test:clojure:a.core-test" "clojure:a.core-test"
                              "clojure:a.core/f"]}]}]
      (is (= ["1 changed file, 1 test namespace to run, 0 skipped"
              "  a.core-test <- a.core/f"]
             (run/lines found))))))

(deftest nothing-changed-runs-nothing
  (is (= [] (:run (plan-after "." {})))))

(deftest a-new-untracked-test-runs
  (let [text (str/replace (files "test/a/other_test.clj") "a.other-test" "a.new-test")]
    (is (= '[a.new-test] (map :ns (:run (plan-after "." {"test/a/new_test.clj" text})))))))

(deftest files-that-are-not-source
  (testing "data moves everything and is named"
    (let [{:keys [run all? because]} (plan-after "." {"data.edn" "{:a 1}"})]
      (is (= 2 (count run)))
      (is (some? all?))
      (is (= ["data.edn"] because))))
  (testing "a file put aside, or an alias no test uses, moves nothing"
    (is (= [] (:run (plan-after "." {"VERSION" "2"
                                     "deps.edn" (str/replace (files "deps.edn") ":v 1" ":v 2")})))))
  (testing "a dependency moves everything"
    (is (= 2 (count (:run (plan-after "." {"deps.edn" (str/replace (files "deps.edn") ":paths" ":deps {x/y {:mvn/version \"1\"}} :paths")})))))))

(deftest an-ignored-file-that-is-gone-runs-everything
  (doseq [path ["src/a/gen.clj" "test/a/gen.clj" "src/a/gen.edn"]]
    (testing path
      (let [root (.toFile (Files/createTempDirectory "murmuration-ignored" (make-array FileAttribute 0)))
            ran (atom nil)
            red? (atom false)
            clojure (assoc @(:clojure run/adapters)
                           :run-tests (fn [{:keys [names]}] (reset! ran (set names)) (not @red?)))
            go (fn [& args]
                 (reset! ran #{})
                 (with-redefs [run/adapters {:clojure (delay clojure)}]
                   (let [code (atom nil)
                         printed (with-out-str (reset! code (run/execute (run/options args) root)))]
                     {:code @code :ran @ran :printed printed})))
            all '#{a.core-test a.other-test}
            ;; one in the test directory is new against HEAD, and a test itself
            still (if (str/starts-with? path "test/") '#{a.gen} #{})]
        (write! root (assoc files ".gitignore" "gen.*\nnotes.txt\n"))
        (git! root "init" "-q")
        (git! root "add" ".")
        (git! root "commit" "-q" "-m" "first")
        (write! root {path (if (str/ends-with? path ".clj") "(ns a.gen)\n(def x 1)\n" "{}")
                      "notes.txt" "mine"})
        (is (= 0 (:code (go))))
        (io/delete-file (io/file root "notes.txt"))
        (is (= still (:ran (go))) "a file outside the classpath does not count")
        (io/delete-file (io/file root path))
        (reset! red? true)
        (dotimes [_ 2]
          (let [r (go)]
            (is (= [1 all] ((juxt :code :ran) r)) "for as long as no run is green")
            (is (str/includes? (:printed r) (str "since the last green run: " path "\n")))))
        (is (= #{} (:ran (go "--plan"))))
        (reset! red? false)
        (is (= [0 all] ((juxt :code :ran) (go))))
        (is (= [0 #{}] ((juxt :code :ran) (go))))))))

(deftest a-run-that-is-not-run-moves-no-record
  (let [root (.toFile (Files/createTempDirectory "murmuration-not-run" (make-array FileAttribute 0)))
        outcome (atom :green)
        clojure (assoc @(:clojure run/adapters) :run-tests (fn [_] {:outcome @outcome}))
        go (fn [ended]
             (reset! outcome ended)
             (with-redefs [run/adapters {:clojure (delay clojure)}]
               (let [code (atom nil)]
                 (with-out-str (reset! code (run/execute {} root)))
                 @code)))]
    (write! root (assoc files ".gitignore" "local.edn\n"))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "first")
    (is (= 0 (go :green)))
    (let [kept (last-run/kept-ignored root)]
      (is (= {} kept))
      (write! root {"src/local.edn" "{}"})
      (is (= [2 1] [(go :not-run) (go :failed)]))
      (is (= kept (last-run/kept-ignored root))))
    (is (= 0 (go :green)))
    (is (= ["src/local.edn"] (keys (last-run/kept-ignored root))))))

(deftest an-ignored-file-that-is-new-runs-everything
  (let [root (.toFile (Files/createTempDirectory "murmuration-new-ignored" (make-array FileAttribute 0)))
        path "src/app/local.edn"
        ran (atom nil)
        red? (atom false)
        clojure (assoc @(:clojure run/adapters)
                       :run-tests (fn [{:keys [names]}] (reset! ran (set names)) (not @red?)))
        go (fn []
             (reset! ran #{})
             (with-redefs [run/adapters {:clojure (delay clojure)}]
               (let [code (atom nil)
                     printed (with-out-str (reset! code (run/execute {} root)))]
                 {:code @code :ran @ran :printed printed})))
        nothing [0 #{}]
        all '#{a.core-test a.other-test}
        everything-and-named (fn []
                               (reset! red? true)
                               (dotimes [_ 2]
                                 (let [r (go)]
                                   (is (= [1 all] ((juxt :code :ran) r)))
                                   (is (str/includes? (:printed r) (str "since the last green run: " path "\n")))))
                               (reset! red? false))
        result (juxt :code :ran)]
    (write! root (assoc files
                        ".gitignore" "local.edn\nlogs/\ngen.clj\n"
                        "murmuration.edn" "{:aside [\"VERSION\" \"src/logs/\"]}"))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "first")
    (testing "it appears after a green run without it"
      (is (= nothing (result (go))))
      (write! root {path "{:bad 1}"})
      (everything-and-named))
    (testing "it was deleted, a run was green, and it is made again with other content"
      (write! root {path "{:good 1}"})
      (is (= [0 all] (result (go))))
      (is (= nothing (result (go))))
      (io/delete-file (io/file root path))
      (is (= [0 all] (result (go))))
      (write! root {path "{:bad 2}"})
      (everything-and-named)
      (is (= [0 all] (result (go)))))
    (testing "a new source file is in the graph: only what reaches it runs"
      (write! root {"src/a/gen.clj" "(ns a.gen)\n(def x 1)\n"})
      (is (= nothing (result (go)))))
    (testing "a file in a directory of :aside does not count: new, changed, gone"
      (write! root {"src/logs/run.log" "one"})
      (is (= nothing (result (go))))
      (write! root {"src/logs/run.log" "two"})
      (is (= nothing (result (go))))
      (io/delete-file (io/file root "src/logs/run.log"))
      (is (= nothing (result (go)))))))

(deftest a-plan-through-a-fake-adapter-needs-no-clojure
  (let [root (.toFile (Files/createTempDirectory "murmuration-plain" (make-array FileAttribute 0)))
        git! (fn [& args]
               (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                               "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                               "-c" "commit.gpgsign=false" args)]
                 (when-not (zero? exit) (throw (ex-info err {:args args})))))
        adapter (plain-adapter {})]
    (write! root {"murmuration.edn" "{:language :plain}"
                  "src/a.txt" "alpha one"
                  "src/b.txt" "bravo one"
                  "test/a_test.txt" "reads src/a"
                  "test/b_test.txt" "reads src/b"})
    (git! "init" "-q")
    (git! "add" ".")
    (git! "commit" "-q" "-m" "first")
    (write! root {"src/a.txt" "alpha two"})
    (let [{:keys [run skip changed]} (run/plan {:root root :since "HEAD" :classpath []
                                                :adapter adapter})]
      (is (= '[{:ns test/a_test
                :why ["test:plain:test/a_test" "plain:src/a"]}]
             run))
      (is (= '[test/b_test] skip))
      (is (= ["src/a.txt"] changed)))))

(deftest a-run-without-a-selected-test-still-compiles-the-project
  (let [root (.toFile (Files/createTempDirectory "murmuration-compile" (make-array FileAttribute 0)))
        asked (atom 0)
        run-with (fn [ok?]
                   (with-redefs [run/adapters {:plain (delay (assoc (plain-adapter {})
                                                                    :run-tests (fn [_] (throw (ex-info "no test to run" {})))
                                                                    :compile (fn [_] (swap! asked inc) {:ok? ok?})))}]
                     (let [code (atom nil)]
                       [(with-out-str (reset! code (run/execute {} root))) @code])))]
    (write! root {"murmuration.edn" "{:language :plain}"
                  "src/a.txt" "alpha"
                  "src/b.txt" "bravo"
                  "test/a_test.txt" "reads src/a"})
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "first")
    (write! root {"src/b.txt" "bravo two"})
    (is (= ["1 changed file, 0 test namespaces to run, 1 skipped\n" 1] (run-with false)))
    (is (= 0 (second (run-with true))))
    (is (= 2 @asked))))

(defn- exception-of [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest adapter-for-picks-the-language
  (let [root (.toFile (Files/createTempDirectory "murmuration-adapters" (make-array FileAttribute 0)))]
    (testing "deps.edn with no :language means :clojure"
      (write! root {"deps.edn" "{:paths [\"src\"]}"})
      (is (= (force (:clojure run/adapters)) (run/adapter-for root))))
    (testing ":language in murmuration.edn selects that adapter"
      (write! root {"murmuration.edn" "{:language :plain}"})
      (let [plain (plain-adapter {})]
        (with-redefs [run/adapters (assoc run/adapters :plain (delay plain))]
          (is (identical? plain (run/adapter-for root))))))
    (testing "neither :language nor deps.edn is one clear line"
      (let [empty (.toFile (Files/createTempDirectory "murmuration-none" (make-array FileAttribute 0)))
            e (exception-of #(run/adapter-for empty))]
        (is (some? e))
        (is (str/includes? (ex-message e) "cannot tell the language"))))
    (testing "an unknown language names what is known"
      (write! root {"murmuration.edn" "{:language :cobol}"})
      (let [e (exception-of #(run/adapter-for root))]
        (is (some? e))
        (is (str/includes? (ex-message e) "no adapter for language :cobol"))
        (is (str/includes? (ex-message e) ":clojure"))))))

(deftest an-unchanged-check-that-throws-counts-as-changed
  (let [root (.toFile (Files/createTempDirectory "murmuration-throw" (make-array FileAttribute 0)))
        git! (fn [& args]
               (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                               "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                               "-c" "commit.gpgsign=false" args)]
                 (when-not (zero? exit) (throw (ex-info err {:args args})))))
        adapter (plain-adapter {:unchanged? (fn [_ _ _ _]
                                              (throw (ex-info "boom" {})))})]
    (write! root {"murmuration.edn" "{:language :plain}"
                  "src/a.txt" "alpha one"
                  "test/a_test.txt" "reads src/a"
                  "data.cfg" "n1"})
    (git! "init" "-q")
    (git! "add" ".")
    (git! "commit" "-q" "-m" "first")
    (write! root {"data.cfg" "n2"})
    (testing "a file the adapter's unchanged? cannot judge moves everything"
      (let [{:keys [all? because]} (run/plan {:root root :since "HEAD" :classpath []
                                              :adapter adapter})]
        (is (some? all?))
        (is (= ["data.cfg"] because))))))

(deftest format-without-plan-is-refused
  (testing "--format with --plan parses"
    (is (= "json" (:format (run/options ["--plan" "--format" "json"]))))
    (is (= "edn" (:format (run/options ["--plan" "--format" "edn"])))))
  (testing "--format without --plan is one clear line, never a value mixed with test output"
    (let [e (exception-of #(run/options ["--format" "json"]))]
      (is (some? e))
      (is (re-find #"--format needs --plan" (ex-message e)))))
  (testing "an unknown format is refused"
    (let [e (exception-of #(run/options ["--plan" "--format" "yaml"]))]
      (is (some? e))
      (is (re-find #"unknown format" (ex-message e))))))

(deftest lines-say-tests-when-the-entries-are-test-functions
  (testing "a Go plan counts tests, not namespaces"
    (let [found {:changed ["price/price.go"] :skip [] :all? nil :because []
                 :run [{:ns (symbol nil "shop-go/price.TestWithTax")
                        :package "shop-go/price" :test "TestWithTax"
                        :why ["test:go:shop-go/price.TestWithTax" "go:shop-go/price.WithTax"]}
                       {:ns (symbol nil "shop-go/cart.TestTotal")
                        :package "shop-go/cart" :test "TestTotal"
                        :why ["test:go:shop-go/cart.TestTotal" "go:shop-go/cart.Cart.Total"]}]}]
      (is (str/starts-with? (first (run/lines found))
                            "1 changed file, 2 tests to run, 0 skipped"))))
  (testing "a Clojure plan still counts test namespaces"
    (let [found {:changed ["src/a/core.clj"] :skip [] :all? nil :because []
                 :run [{:ns 'a.core-test
                        :why ["test:clojure:a.core-test" "clojure:a.core-test/t" "clojure:a.core/f"]}]}]
      (is (str/starts-with? (first (run/lines found))
                            "1 changed file, 1 test namespace to run, 0 skipped")))))
