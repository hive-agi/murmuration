(ns murmuration.go-plan-test
  "The Go plan on a repository holding a copy of examples/shop-go, with the
  analyzer stood in by the recorded JSON so no go toolchain is needed here."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.run :as run]
            [cheshire.core :as json]
            [murmuration.adapter.go-project :as go])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def shop-go (io/file "examples/shop-go"))

(defn- files-of [dir]
  (let [root (.toPath dir)]
    (into {} (for [^java.io.File f (file-seq dir)
                   :let [path (str (.relativize root (.toPath f)))]
                   :when (and (.isFile f) (not (str/starts-with? path ".")))]
               [path (slurp f)]))))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- copy!
  "examples/shop-go in a temporary git repository; returns {:root :files}."
  []
  (let [root (.toFile (Files/createTempDirectory "murmuration-go-plan" (make-array FileAttribute 0)))
        files (files-of shop-go)]
    (doseq [[p text] files :let [f (io/file root p)]]
      (io/make-parents f)
      (spit f text))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "shop-go")
    {:root root :files files}))

(defn- fixture-map []
  (json/parse-string (slurp "test/fixtures/shop-go-graph.json") false))

(defn- edit-subject
  "The fixture JSON text with the body of subject `id` replaced by `new-body`.
  A nil `new-body` removes the subject (a deleted definition)."
  [id new-body]
  (let [data (fixture-map)
        data (update data "subjects"
                     (fn [ss]
                       (mapv (fn [s]
                               (if (= id (get s "id"))
                                 (if (nil? new-body)
                                   nil
                                   (assoc s "body" new-body))
                                 s))
                             (remove nil? ss))))]
    (json/generate-string data)))

(defn- add-subject
  "The fixture JSON text with one subject map (string keys) added."
  [subject]
  (json/generate-string (update (fixture-map) "subjects" conj subject)))

(defn- put-file!
  "Write `text` to `path` under `root`, making the parent directories."
  [root path text]
  (let [f (io/file root path)]
    (io/make-parents f)
    (spit f text)))

(defn- with-analyzer
  "Run `f` with the analyzer shell call stood in. A call whose command is git
  reaches the real shell; an analyzer call on the old checkout (`-dir` under a
  `/old` directory) answers the recorded fixture, and one on the working tree
  answers `new-text` (the fixture unless a test differs it)."
  ([f] (with-analyzer f nil))
  ([f new-text]
   (let [real shell/sh
         old-text (slurp "test/fixtures/shop-go-graph.json")
         new-text (or new-text old-text)]
     (with-redefs [shell/sh (fn [& args]
                              (if (= "git" (first args))
                                (apply real args)
                                (let [dir (second (drop-while #(not= "-dir" %) args))
                                      old-dir? (boolean (when dir (str/includes? dir "/old")))]
                                  {:exit 0 :out (if old-dir? old-text new-text) :err ""})))]
       (f)))))

(defn- plan-of
  "The plan of `root`, with the analyzer answering the fixture and `new-text`
  (the fixture unless given)."
  ([root] (plan-of root nil))
  ([root new-text]
   (with-analyzer
     (fn []
       (run/plan {:root root :since "HEAD" :classpath []}))
     new-text)))

(defn- ran [found] (set (map (comp str :ns) (:run found))))

(deftest a-changed-go-file-selects-the-tests-its-binary-reaches
  (let [{:keys [root files]} (copy!)
        new-graph (edit-subject "go:shop-go/price.WithTax"
                                "{ return cents + (cents*TaxBasisPoints)/8 }")]
    (spit (io/file root "price/price.go") (str/replace (files "price/price.go") "10000" "8"))
    (let [found (plan-of root new-graph)]
      (testing "the selected tests are Go test functions, printed package.TestName"
        (is (= #{"shop-go/cart.TestTotal"
                 "shop-go/price.TestWithTax"
                 "shop-go/report.TestRender"
                 "shop-go/report.TestReceiptComputed"}
               (ran found))))
      (testing "a selected test says why, a path through the graph"
        (let [why (some #(when (= "shop-go/price.TestWithTax" (str (:ns %))) (:why %)) (:run found))]
          (is (seq why))
          (is (= (first why) "test:go:shop-go/price.TestWithTax"))))
      (testing "the plan data groups tests by the package go test runs"
        (let [data (run/plan-data found)
              by-pkg (into {} (map (juxt :package identity)) (:packages data))]
          (is (= :go (:language data)))
          (is (= "HEAD" (:since data)))
          (is (= ["shop-go/cart" "shop-go/price" "shop-go/report"]
                 (mapv :package (:packages data))))
          (is (= ["TestWithTax"] (:tests (get by-pkg "shop-go/price")))))))))

(deftest the-plan-of-an-unchanged-tree-is-empty-and-says-so
  (let [{:keys [root]} (copy!)
        data (run/plan-data (plan-of root))]
    (is (= [] (:packages data)))
    (is (nil? (:all? data)))
    (is (= 9 (:skipped data)))
    (is (= "nothing changed" (:say data)))))

(deftest changed-files-of-every-kind
  (let [{:keys [root files]} (copy!)]
    (testing "a changed testdata file moves the test that reads it"
      (let [new-graph (edit-subject "file:report/testdata/receipt.txt" "updated-bytes")]
        (spit (io/file root "report/testdata/receipt.txt") "total 999\n")
        (is (= #{"shop-go/report.TestReceiptLiteral" "shop-go/report.TestReceiptComputed"}
               (ran (plan-of root new-graph))))
        (spit (io/file root "report/testdata/receipt.txt") (files "report/testdata/receipt.txt"))))
    (testing "a changed go.mod runs everything"
      (let [new-graph (edit-subject "file:go.mod" "updated-gomod")]
        (spit (io/file root "go.mod") (str (files "go.mod") "\n// touched\n"))
        (let [found (plan-of root new-graph)]
          (is (= 9 (count (:run found))))
          (is (some? (:all? found))))
        (spit (io/file root "go.mod") (files "go.mod"))))
    (testing "a file put aside moves only what reads files or runs programs"
      (spit (io/file root "murmuration.edn") "{:aside [\"NOTES.md\" \"murmuration.edn\"]}")
      (spit (io/file root "NOTES.md") "ordinary\n")
      (let [found (plan-of root)]
        (is (= #{"shop-go/report.TestReceiptComputed"} (ran found)))
        (testing "the uncertain lookup reads in words in the plan data"
          (let [data (run/plan-data found)
                why (get-in data [:packages 0 :why "TestReceiptComputed"])]
            (is (string? why))
            (is (re-find #"^reads files or runs programs: " why))))))
    (testing "a changed file that is neither source nor a file subject moves everything"
      (spit (io/file root "data.cfg") "work in progress\n")
      (let [found (plan-of root)]
        (is (= 9 (count (:run found))))
        (is (re-find #"affects-all" (str (:all? found))))))))

(deftest a-go-file-below-a-nested-module-moves-everything
  (let [{:keys [root]} (copy!)]
    (doseq [[p text] {"nested/go.mod" "module example.com/nested\n\ngo 1.24\n"
                      "nested/nested.go" "package nested\n\nfunc F() int { return 1 }\n"}]
      (let [f (io/file root p)]
        (io/make-parents f)
        (spit f text)))
    (git! root "add" "nested/go.mod" "nested/nested.go")
    (git! root "commit" "-q" "-m" "nested module")
    (spit (io/file root "nested/nested.go") "package nested\n\nfunc F() int { return 2 }\n")
    (let [found (plan-of root)]
      (is (= 9 (count (:run found))) "a file the graph does not cover runs everything")
      (is (some? (:all? found)))
      (is (some #{"nested/nested.go"} (:because found))))))

(deftest adapter-for-picks-go-from-go-mod
  (let [root (.toFile (Files/createTempDirectory "murmuration-go-mod" (make-array FileAttribute 0)))]
    (spit (io/file root "go.mod") "module example.com/x\n\ngo 1.24\n")
    (is (identical? (force (:go run/adapters)) (run/adapter-for root)))
    (testing "a deps.edn beside it wins: a Clojure project"
      (spit (io/file root "deps.edn") "{:paths [\"src\"]}")
      (is (identical? (force (:clojure run/adapters)) (run/adapter-for root))))
    (testing ":language in murmuration.edn wins over both"
      (spit (io/file root "murmuration.edn") "{:language :go}")
      (is (identical? (force (:go run/adapters)) (run/adapter-for root))))))

(defn- build-analyzer!
  "Build adapters/go into a temp binary with a private GOCACHE and return its
  absolute path, or nil when the go program cannot be started: then the test
  prints one line \"skipped: no go program\" and passes, unless CI is true,
  where a missing go stays an error. A go build that starts and fails is an
  error."
  []
  (let [dir (.toFile (Files/createTempDirectory "murmuration-go-build" (make-array FileAttribute 0)))
        exe (io/file dir "murmuration-go")
        cache (io/file dir "gocache")
        home (System/getProperty "user.home")
        env (assoc (into {} (map (fn [[k v]] [(str k) (str v)]) (System/getenv)))
                   "GOCACHE" (.getAbsolutePath cache)
                   "HOME" home
                   "GOPATH" (str home "/go"))
        result (try
                 (shell/sh "go" "build" "-o" (.getAbsolutePath exe) "."
                           :dir (.getAbsolutePath (io/file "adapters/go"))
                           :env env)
                 (catch java.io.IOException e
                   (if (str/blank? (System/getenv "CI"))
                     {:no-go true}
                     (throw (ex-info (str "go build of the analyzer could not start (a go toolchain is required): "
                                          (or (ex-message e) (str e)))
                                     {})))))]
    (if (:no-go result)
      (do (println "skipped: no go program")
          nil)
      (let [{:keys [exit out err]} result]
        (when-not (zero? exit)
          (throw (ex-info (str "go build of the analyzer failed (a go toolchain is required): " err out)
                          {:exit exit})))
        (.getAbsolutePath exe)))))

(deftest an-unchanged-tree-with-a-test-naming-git-selects-nothing
  (when-let [analyzer (build-analyzer!)]
    (let [{:keys [root]} (copy!)]
      (put-file! root "murmuration.edn" (pr-str {:analyzer [analyzer]}))
      (put-file! root "report/gitname_test.go"
                 (str "package report_test\n\nimport \"testing\"\n\n"
                      "var gitName = \".git\"\n\n"
                      "func TestGitName(t *testing.T) {\n"
                      "\tif gitName == \"\" {\n\t\tt.Fatal(\"git\")\n\t}\n}\n"))
      (git! root "add" ".")
      (git! root "commit" "-q" "-m" "git name test")
      (let [found (run/plan {:root root :since "HEAD" :classpath []})
            data (run/plan-data found)]
        (is (nil? (:all? found)))
        (is (= [] (:run found))
            "an unchanged tree with a test naming .git selects nothing")
        (is (= 10 (:skipped data)))
        (is (= "nothing changed" (:say data)))))))

(deftest tags-from-the-command-line-win-over-murmuration-edn
  (let [{:keys [root]} (copy!)]
    (spit (io/file root "murmuration.edn") "{:tags [:from-file]}")
    (let [seen (atom [])
          real shell/sh]
      (with-redefs [shell/sh (fn [& args]
                               (if (= "git" (first args))
                                 (apply real args)
                                 (do (swap! seen conj args)
                                     {:exit 0 :out (slurp "test/fixtures/shop-go-graph.json") :err ""})))]
        (run/plan {:root root :since "HEAD" :classpath [] :tags ["integration" "firebird"]})
        (is (some (fn [args] (some #{"integration,firebird"} args)) @seen)
            "the command-line tags reach the analyzer")
        (reset! seen [])
        (let [found (run/plan {:root root :since "HEAD" :classpath []})]
          (is (= ["from-file"] (:tags found)))
          (is (some (fn [args] (some #{"from-file"} args)) @seen)))))))

(deftest key-invalidates-a-recorded-baseline
  (let [{:keys [root]} (copy!)]
    (with-analyzer
      (fn []
        (testing "the key is part of the plan and the baseline"
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :key ["db=1" "go=1.27"]})]
            (is (= ["db=1" "go=1.27"] (:key found)))))
        (testing "a differing key in the baseline makes everything run"
          (baseline/save! root (assoc (baseline/state root) :key ["db=0"]))
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :key ["db=1"]})]
            (is (= 9 (count (:run found))))
            (is (re-find #"baseline key changed" (str (:all? found))))
            (is (some #(str/includes? % "+key db=1") (:because found)))))
        (testing "the same key and no edit runs nothing"
          (let [state (assoc (baseline/state root) :key ["db=1"])
                tree (:tree state)]
            (baseline/save! root state)
            (let [found (run/plan {:root root :since tree :tree tree :classpath []
                                   :key ["db=1"]})]
              (is (= [] (:run found))))))))))

(deftest an-unreadable-baseline-makes-everything-run
  (let [{:keys [root]} (copy!)]
    (with-analyzer
      (fn []
        (testing "no baseline file at all is fine: the key differs from nothing"
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :key ["db=1"]})]
            (is (= [] (:run found)))
            (is (nil? (:all? found)))))
        (testing "a baseline file that cannot be read runs everything and says so"
          (baseline/save! root (assoc (baseline/state root) :key ["db=1"]))
          (let [f (baseline/record-file root)]
            (.mkdirs (.getParentFile f))
            (spit f "{:not closed"))
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :key ["db=1"]})]
            (is (= 9 (count (:run found))))
            (is (re-find #"baseline" (str (:all? found))))
            (is (re-find #"cannot be read" (str (:all? found))))
            (is (some #(re-find #"baseline" %) (:because found)))))))))

(deftest a-baseline-that-is-there-and-does-not-load-is-an-error
  (let [{:keys [root]} (copy!)]
    (with-analyzer
      (fn []
        (testing "the file is there and baseline/load answers nil: an error with a reason"
          (baseline/save! root (baseline/state root))
          (let [f (baseline/record-file root)
                data (slurp f)]
            (spit f (str/replace data (:tree (baseline/state root))
                                 "1111111111111111111111111111111111111111")))
          (is (nil? (baseline/load root)))
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"baseline" (str (:all? found))))
            (is (re-find #"does not load|cannot be loaded|tree" (str (:all? found))))
            (is (some #(re-find #"baseline" %) (:because found)))))))))

(deftest tags-invalidate-a-recorded-baseline
  (let [{:keys [root]} (copy!)]
    (with-analyzer
      (fn []
        (testing "baseline/state records the tags"
          (is (= [] (:tags (baseline/state root {} [])))
              "a Clojure state records no tags as []")
          (is (= [] (:tags (baseline/state root {:tags []} [])))))
        (testing "a baseline that records other tags runs everything"
          (baseline/save! root (assoc (baseline/state root) :tags ["integration"]))
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :tags []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"baseline tags changed" (str (:all? found))))
            (is (some #(str/includes? % "integration") (:because found)))))
        (testing "the same tags and no edit runs nothing"
          (let [state (assoc (baseline/state root) :tags ["integration"])
                tree (:tree state)]
            (baseline/save! root state)
            (let [found (run/plan {:root root :since tree :tree tree :classpath []
                                   :tags ["integration"]})]
              (is (= [] (:run found))))))
        (testing "tags are compared as sets: order does not matter"
          (let [state (assoc (baseline/state root) :tags ["a" "b"])
                tree (:tree state)]
            (baseline/save! root state)
            (let [found (run/plan {:root root :since tree :tree tree :classpath []
                                   :tags ["b" "a"]})]
              (is (= [] (:run found)))
              (is (nil? (:all? found))))))
        (testing "a baseline without :tags counts as recorded with []"
          (baseline/save! root (dissoc (baseline/state root) :tags))
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :tags ["other"]})]
            (is (= 9 (count (:run found))) "a baseline without :tags is compared as []")
            (is (re-find #"baseline tags changed" (str (:all? found))))))
        (testing "a recorded baseline written by baseline/state alone runs with other tags"
          (baseline/save! root (baseline/state root {:tags []} []))
          (let [found (run/plan {:root root :since "HEAD" :classpath [] :tags ["integration"]})]
            (is (= 9 (count (:run found))))
            (is (re-find #"baseline tags changed" (str (:all? found))))))
        (testing "the same tags and no edit runs nothing, with a real baseline/state"
          (let [state (baseline/state root {:tags ["integration"]} [])
                tree (:tree state)]
            (baseline/save! root state)
            (let [found (run/plan {:root root :since tree :tree tree :classpath []
                                   :tags ["integration"]})]
              (is (= [] (:run found)))
              (is (nil? (:all? found))))))))))

(deftest tags-option-needs-a-value
  (testing "--tags without a value is refused with one clear line"
    (let [e (try (run/options ["--tags"]) nil (catch Exception e e))]
      (is (some? e))
      (is (re-find #"--tags needs" (ex-message e)))
      (is (not (str/includes? (ex-message e) "\n")))))
  (testing "a value that starts with -- is a missing value"
    (let [e (try (run/options ["--tags" "--plan"]) nil (catch Exception e e))]
      (is (some? e))
      (is (re-find #"--tags needs" (ex-message e)))
      (is (not (str/includes? (ex-message e) "\n"))))
    (let [e (try (run/options ["--key" "--plan"]) nil (catch Exception e e))]
      (is (some? e))
      (is (re-find #"--key needs" (ex-message e)))
      (is (not (str/includes? (ex-message e) "\n")))))
  (testing "--tags a,b parses"
    (is (= ["a" "b"] (:tags (run/options ["--tags" "a,b"])))))
  (testing "--key TEXT parses"
    (is (= ["db=1"] (:key (run/options ["--key" "db=1"]))))))

(defn- copy-below!
  "examples/shop-go copied to `below` of a new git repository, committed; returns
  {:top :root}."
  [below]
  (let [top (.toFile (Files/createTempDirectory "murmuration-go-top" (make-array FileAttribute 0)))
        root (io/file top below)
        files (files-of shop-go)]
    (doseq [[p text] files :let [f (io/file root p)]]
      (io/make-parents f)
      (spit f text))
    (git! top "init" "-q")
    (git! top "add" ".")
    (git! top "commit" "-q" "-m" "shop-go")
    {:top top :root root :files files}))

(deftest a-module-in-a-subdirectory-runs-everything-when-its-build-reaches-outside
  (testing "a replace to a local directory outside root runs everything, with that reason"
    (let [{:keys [top root]} (copy-below! "mods/one")
          _ (put-file! top "mods/other/go.mod" "module example.com/other\n\ngo 1.24\n")
          _ (put-file! root "go.mod"
                       (str (slurp (io/file root "go.mod"))
                            "\nreplace example.com/other => ../other\n"))
          _ (git! top "add" ".")
          _ (git! top "commit" "-q" "-m" "replace")]
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"replace" (str (:all? found))))
            (is (re-find #"outside" (str (:all? found))))
            (is (some #(re-find #"go\.mod" %) (:because found))))))))
  (testing "a go.work at root or above it (up to the repository root) runs everything"
    (let [{:keys [top root]} (copy-below! "mods/one")]
      (put-file! top "go.work" "go 1.24\n\nuse ./mods/one\n")
      (git! top "add" "go.work")
      (git! top "commit" "-q" "-m" "go.work")
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"go\.work" (str (:all? found)))))))))
  (testing "a replace inside root and no go.work changes nothing"
    (let [{:keys [top root files]} (copy-below! "mods/one")]
      (put-file! root "sub/go.mod" "module example.com/sub\n\ngo 1.24\n")
      (put-file! root "go.mod" (str (files "go.mod") "\nreplace example.com/sub => ./sub\n"))
      (git! top "add" ".")
      (git! top "commit" "-q" "-m" "inside replace")
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= [] (:run found)))
            (is (nil? (:all? found)))))))))

(deftest go-work-walks-up-to-the-filesystem-root-and-honours-gowork
  (testing "a go.work above the git top-level still applies"
    (let [outer (.toFile (Files/createTempDirectory "murmuration-gowork" (make-array FileAttribute 0)))
          top (io/file outer "repo")
          root (io/file top "mods/one")
          files (files-of shop-go)]
      (doseq [[p text] files :let [f (io/file root p)]]
        (io/make-parents f)
        (spit f text))
      (git! top "init" "-q")
      (git! top "add" ".")
      (git! top "commit" "-q" "-m" "shop-go")
      (put-file! outer "go.work" "go 1.24\n\nuse ./repo/mods/one\n")
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"go\.work" (str (:all? found)))))
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (some? (:all? found))))))
      (testing "GOWORK=off means no go.work"
        (is (nil? (go/outside-build?
                   root {"GOWORK" "off"}))))
      (testing "GOWORK=<path> means that file"
        (is (some? (go/outside-build?
                    root {"GOWORK" (.getAbsolutePath (io/file outer "go.work"))}))))))
  (testing "a go.work in root itself whose use names a directory outside root runs everything"
    (let [{:keys [top root]} (copy-below! "mods/one")
          _ (put-file! top "mods/other/go.mod" "module example.com/other\n\ngo 1.24\n")
          _ (put-file! root "go.work" "go 1.24\n\nuse (\n\t.\n\t../other\n)\n")
          _ (git! top "add" ".")
          _ (git! top "commit" "-q" "-m" "go.work use outside")]
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"go\.work" (str (:all? found))))
            (is (re-find #"outside" (str (:all? found))))
            (is (some #{"go.work"} (:because found))))))))
  (testing "a go.work in root itself whose replace names a directory outside root runs everything"
    (let [{:keys [top root]} (copy-below! "mods/one")
          _ (put-file! top "mods/other/go.mod" "module example.com/other\n\ngo 1.24\n")
          _ (put-file! root "go.work"
                       "go 1.24\n\nuse .\n\nreplace example.com/other => ../other\n")
          _ (git! top "add" ".")
          _ (git! top "commit" "-q" "-m" "go.work replace outside")]
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"outside" (str (:all? found)))))))))
  (testing "a go.work in root that names only directories inside root changes nothing"
    (let [{:keys [top root]} (copy-below! "mods/one")
          _ (put-file! root "sub/go.mod" "module example.com/sub\n\ngo 1.24\n")
          _ (put-file! root "go.work" "go 1.24\n\nuse (\n\t.\n\t./sub\n)\n")
          _ (git! top "add" ".")
          _ (git! top "commit" "-q" "-m" "go.work inside")]
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= [] (:run found)))
            (is (nil? (:all? found))))))))
  (testing "a quoted replace target outside root counts like the bare one"
    (let [{:keys [top root]} (copy-below! "mods/one")
          _ (put-file! top "mods/other/go.mod" "module example.com/other\n\ngo 1.24\n")
          _ (put-file! root "go.mod"
                       (str (slurp (io/file root "go.mod"))
                            "\nreplace example.com/other => \"../other\"\n"))
          _ (git! top "add" ".")
          _ (git! top "commit" "-q" "-m" "quoted replace")]
      (with-analyzer
        (fn []
          (let [found (run/plan {:root root :since "HEAD" :classpath []})]
            (is (= 9 (count (:run found))))
            (is (re-find #"replace" (str (:all? found))))
            (is (some #{"go.mod"} (:because found)))))))))

(deftest plan-data-is-one-value-with-the-agreed-keys
  (let [{:keys [root files]} (copy!)
        new-graph (edit-subject "go:shop-go/price.WithTax"
                                "{ return cents + (cents*TaxBasisPoints)/8 }")]
    (spit (io/file root "price/price.go") (str/replace (files "price/price.go") "10000" "8"))
    (let [data (run/plan-data (plan-of root new-graph))]
      (is (= #{:language :tags :since :all? :key :packages :skipped :changed :say}
             (set (keys data))))
      (is (every? #(= #{:package :tests :why} (set (keys %))) (:packages data)))
      (let [why (get-in data [:packages 0 :why])]
        (is (every? #(or (nil? %) (vector? %) (string? %)) (vals why)))))))

(deftest plan-data-takes-package-and-name-from-the-subject-not-from-a-slash
  (let [found {:language :go :tags [] :since "HEAD" :all? nil :key []
               :skip [] :changed ["x.go"]
               :run [{:ns (symbol nil "shop.TestX") :package "shop" :test "TestX"
                      :why ["test:go:shop.TestX" "go:shop.Fn"]}]}
        data (run/plan-data found)]
    (is (= ["shop"] (mapv :package (:packages data))) "a module path with no slash still gives its package")
    (is (= ["TestX"] (get-in data [:packages 0 :tests])))))

(deftest plan-data-falls-back-to-splitting-a-non-go-name
  (let [found {:language :clojure :tags [] :since "HEAD" :all? nil :key []
               :skip [] :changed ["src/a.clj"]
               :run [{:ns 'a.core-test :why ["test:clojure:a.core-test" "clojure:a.core/f"]}]}
        data (run/plan-data found)]
    (is (= ["a.core-test"] (mapv :package (:packages data))))
    (is (= ["a.core-test"] (get-in data [:packages 0 :tests])))))

(defn- bar-split
  "`s` split on every \"|\" character, without a regex."
  [s]
  (loop [i 0 from 0 acc []]
    (let [j (str/index-of s "|" i)]
      (if j
        (recur (inc j) (inc j) (conj acc (subs s from j)))
        (conj acc (subs s from))))))

(defn- go-test-events
  "The -json output of one go test call for `argv` (-run PATTERN PKG): every
  name in the pattern ran and passed, and so did the package; `fail` makes
  them fail."
  [argv fail]
  (let [pkg (last argv)
        pat (second (drop-while #(not= "-run" %) argv))
        names (if pat (->> (subs pat 2 (- (count pat) 2))
                           bar-split
                           sort)
                [])
        events (mapcat (fn [n]
                         [{:Action "run" :Package pkg :Test n}
                          {:Action (if fail "fail" "pass") :Package pkg :Test n}])
                       names)]
    (str (str/join "\n" (map #(json/generate-string %) events)) "\n")))

(deftest a-go-project-without-plan-runs-the-selected-tests
  (let [{:keys [root files]} (copy!)
        new-graph (edit-subject "go:shop-go/price.WithTax"
                                "{ return cents + (cents*TaxBasisPoints)/8 }")
        old-text (slurp "test/fixtures/shop-go-graph.json")
        _ (spit (io/file root "price/price.go") (str/replace (files "price/price.go") "10000" "8"))
        calls (atom [])
        real shell/sh
        with-go (fn [exit f]
                  (with-redefs [shell/sh (fn [& args]
                                           (cond
                                             (contains? #{"git" "tar"} (first args)) (apply real args)
                                             (and (= "go" (first args)) (= "test" (second args)))
                                             (let [argv (vec (take-while #(not (keyword? %)) args))]
                                               (swap! calls conj argv)
                                               {:exit exit :out (go-test-events argv (not (zero? exit))) :err ""})
                                             :else (let [dir (second (drop-while #(not= "-dir" %) args))]
                                                     {:exit 0 :out (if (str/includes? (str dir) "/old") old-text new-graph) :err ""})))]
                    (f)))]
    (testing "--plan runs nothing"
      (with-go 0 (fn []
                   (is (= 0 (run/execute (run/options ["--plan"]) root)))
                   (is (= [] @calls)))))
    (testing "without --plan the selected tests run with go test -json and exit 0 on success"
      (reset! calls [])
      (let [code (with-go 0 (fn [] (run/execute (run/options []) root)))]
        (is (= 0 code))
        (is (= [["go" "test" "-json" "-tags" "" "-run" "^(TestTotal)$" "shop-go/cart"]
                ["go" "test" "-json" "-tags" "" "-run" "^(TestWithTax)$" "shop-go/price"]
                ["go" "test" "-json" "-tags" "" "-run" "^(TestReceiptComputed|TestRender)$" "shop-go/report"]]
               @calls))))
    (testing "a failing go test exits 1 and the output is passed through"
      (reset! calls [])
      (let [code (atom nil)
            printed (with-go 1 (fn []
                                 (with-out-str
                                   (reset! code (run/execute (run/options []) root)))))]
        (is (= 1 @code))
        (is (str/includes? printed "\"Action\":\"fail\""))))
    (testing "go flags and tags from murmuration.edn reach the go test call"
      (reset! calls [])
      (put-file! root "murmuration.edn"
                 (pr-str {:go-flags ["-count=1"] :tags ["integration"]}))
      (is (= 0 (with-go 0 (fn [] (run/execute (run/options []) root)))))
      (is (= ["go" "test" "-json" "-count=1" "-tags" "integration" "-run" "^(TestTotal)$" "shop-go/cart"]
             (first @calls))))))

(deftest a-build-input-is-never-made-known-by-a-file-subject
  (testing "a changed vendored .go file runs everything, also when a file subject names it"
    (let [{:keys [root]} (copy!)]
      (put-file! root "vendor/example.com/x/x.go" "package x\n\nfunc F() {}\n")
      (git! root "add" "vendor/example.com/x/x.go")
      (git! root "commit" "-q" "-m" "vendor")
      (spit (io/file root "vendor/example.com/x/x.go") "package x\n\nfunc F() { _ = 1 }\n")
      (let [new-graph (add-subject {"id" "file:vendor/example.com/x/x.go" "kind" "file"
                                    "lang" "go" "file" "vendor/example.com/x/x.go"
                                    "interface" "" "body" "changed"})
            found (plan-of root new-graph)]
        (is (= 9 (count (:run found)))
            "the build input runs everything, never a test only")
        (is (some? (:all? found)))
        (is (some #{"vendor/example.com/x/x.go"} (:because found))))))
  (testing "an :aside entry does not hide a build input"
    (let [{:keys [root]} (copy!)]
      (put-file! root "vendor/example.com/x/x.go" "package x\n\nfunc F() {}\n")
      (put-file! root "murmuration.edn" "{:aside [\"vendor/\"]}")
      (git! root "add" ".")
      (git! root "commit" "-q" "-m" "vendor")
      (spit (io/file root "vendor/example.com/x/x.go") "package x\n\nfunc F() { _ = 1 }\n")
      (let [found (plan-of root)]
        (is (= 9 (count (:run found))))
        (is (some? (:all? found))))))
  (testing "a native source file outside testdata runs everything, also with a file subject"
    (let [{:keys [root]} (copy!)]
      (put-file! root "price/asm_amd64.s" "TEXT \u00b7x(SB),0,$0\n")
      (git! root "add" "price/asm_amd64.s")
      (git! root "commit" "-q" "-m" "asm")
      (spit (io/file root "price/asm_amd64.s") "TEXT \u00b7y(SB),0,$0\n")
      (let [new-graph (add-subject {"id" "file:price/asm_amd64.s" "kind" "file"
                                    "lang" "go" "file" "price/asm_amd64.s"
                                    "interface" "" "body" "changed"})
            found (plan-of root new-graph)]
        (is (= 9 (count (:run found)))
            "a file subject never makes a native build input known")
        (is (some? (:all? found)))
        (is (some #{"price/asm_amd64.s"} (:because found))))))
  (testing "a build input that looks like prose is still a build input"
    (testing "a text file below vendor/ that a vendored package embeds"
      (let [{:keys [root]} (copy!)]
        (put-file! root "vendor/example.com/x/list.txt" "one\n")
        (git! root "add" "vendor/example.com/x/list.txt")
        (git! root "commit" "-q" "-m" "vendor")
        (spit (io/file root "vendor/example.com/x/list.txt") "two\n")
        (let [new-graph (add-subject {"id" "file:vendor/example.com/x/list.txt" "kind" "file"
                                      "lang" "go" "file" "vendor/example.com/x/list.txt"
                                      "interface" "" "body" "changed"})
              found (plan-of root new-graph)]
          (is (= 9 (count (:run found))) "prose? must not hide a build input")
          (is (some? (:all? found)))
          (is (some #{"vendor/example.com/x/list.txt"} (:because found))))))
    (testing "a .go file of a nested module below docs/"
      (let [{:keys [root]} (copy!)]
        (put-file! root "docs/nested/go.mod" "module example.com/nested\n\ngo 1.24\n")
        (put-file! root "docs/nested/doc.go" "package doc\n\nfunc F() {}\n")
        (git! root "add" "docs/nested/go.mod" "docs/nested/doc.go")
        (git! root "commit" "-q" "-m" "nested docs module")
        (spit (io/file root "docs/nested/doc.go") "package doc\n\nfunc F() { _ = 1 }\n")
        (let [found (plan-of root)]
          (is (= 9 (count (:run found))) "docs/ prose? must not hide a nested module's source")
          (is (some? (:all? found)))
          (is (some #{"docs/nested/doc.go"} (:because found))))))))
