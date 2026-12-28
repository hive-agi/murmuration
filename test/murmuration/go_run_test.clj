(ns murmuration.go-run-test
  "A Go run and the record it leaves: what is written, when, and what makes a
  recorded run no longer apply. The shell is stood in, so no go toolchain is
  needed; real go runs are in murmuration.go-toolchain-test."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.last-run :as last-run]
            [murmuration.go-shop :as shop]
            [murmuration.run :as run]
            [clojure.java.shell :as shell]
            [clojure.edn :as edn])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private go-version "go version go1.27.5 linux/amd64")

(def ^:private faster-tax
  "The graph after an edit of price.WithTax."
  (delay (shop/edit-subject "go:shop-go/price.WithTax"
                            "{ return cents + (cents*TaxBasisPoints)/8 }")))

(defn- edit-tax! [{:keys [root files]}]
  (shop/put-file! root "price/price.go" (str/replace (files "price/price.go") "10000" "8")))

(defn- go-run
  "murmuration.run with the arguments `args` in `root`, the shell stood in by
  `stub`: {:code :printed :asked}, `asked` being package -> test names."
  [root args stub]
  (let [asked (atom {})
        code (atom nil)
        go-test (or (:go-test stub) (fn [argv] {:exit 0 :out (shop/go-test-json argv) :err ""}))
        printed (with-out-str
                  (shop/with-stub-shell
                    (assoc stub :go-test (fn [argv]
                                           (swap! asked assoc (shop/asked-package argv) (shop/asked-names argv))
                                           (go-test argv)))
                    #(reset! code (run/execute (run/options args) root))))]
    {:code @code :printed printed :asked @asked}))

(defn- asked-count [r] (count (mapcat val (:asked r))))

(deftest a-go-project-runs-without-plan
  (let [{:keys [root] :as shop} (shop/copy! {"murmuration.edn" (pr-str {:go-flags ["-short"]
                                                                        :tags ["integration"]})})
        calls (atom [])
        go-test (fn [argv]
                  (swap! calls conj argv)
                  {:exit 0 :out (shop/go-test-json argv) :err ""})]
    (edit-tax! shop)
    (testing "--plan runs nothing"
      (is (= 0 (:code (go-run root ["--plan"] {:new-text @faster-tax :go-test go-test}))))
      (is (= [] @calls)))
    (testing "without it, go test runs once per package, with the go flags and the tags"
      (is (= 0 (:code (go-run root ["--since" "HEAD"] {:new-text @faster-tax :go-test go-test}))))
      (is (= (for [[pkg pattern] [["shop-go/cart" "^(TestTotal)$"]
                                  ["shop-go/price" "^(TestWithTax)$"]
                                  ["shop-go/report" "^(TestReceiptComputed|TestRender)$"]]]
               ["go" "test" "-json" "-count=1" "-tags" "integration" "-run" pattern pkg "-short"])
             @calls)))))

(deftest a-green-run-is-recorded-and-the-next-one-starts-from-it
  (let [{:keys [root] :as shop} (shop/copy!)]
    (testing "with no record every test runs, and the reason says so"
      (let [r (go-run root [] {})]
        (is (= 0 (:code r)))
        (is (= 9 (asked-count r)))
        (is (str/includes? (:printed r) "everything runs: no green run is recorded yet"))))
    (testing "the record holds the tree, the tags, the go flags, the go version and the key"
      (let [st (baseline/load root)]
        (is (= (baseline/current-tree root) (:tree st)))
        (is (= {:tags [] :go-flags [] :go-version go-version :key []}
               (select-keys st [:tags :go-flags :go-version :key])))))
    (testing "with no edit nothing runs"
      (let [r (go-run root [] {})]
        (is (= [0 {}] [(:code r) (:asked r)]))
        (is (str/includes? (:printed r) "0 changed files, 0 tests to run, 9 skipped"))))
    (edit-tax! shop)
    (testing "--plan shows what the next run would run, and records nothing"
      (let [before (baseline/load root)
            r (go-run root ["--plan"] {:new-text @faster-tax})]
        (is (= {} (:asked r)))
        (is (str/includes? (:printed r) "1 changed file, 4 tests to run, 5 skipped"))
        (is (= before (baseline/load root)))))
    (testing "an edit runs what it reaches, and is recorded in its turn"
      (let [r (go-run root [] {:new-text @faster-tax})]
        (is (= {"shop-go/cart" ["TestTotal"]
                "shop-go/price" ["TestWithTax"]
                "shop-go/report" ["TestReceiptComputed" "TestRender"]}
               (:asked r)))
        (is (= (baseline/current-tree root) (:tree (baseline/load root))))))))

(deftest a-run-that-is-not-green-records-nothing
  (let [{:keys [root] :as shop} (shop/copy!)
        _ (go-run root [] {})
        before (baseline/load root)]
    (is (some? before))
    (edit-tax! shop)
    (testing "a failing test"
      (let [r (go-run root [] {:new-text @faster-tax
                               :go-test (fn [argv]
                                          {:exit 1 :out (shop/go-test-json argv :action "fail") :err ""})})]
        (is (= 1 (:code r)))
        (is (= before (baseline/load root)))))
    (testing "exit code 0, but a selected test did not run"
      (let [r (go-run root [] {:new-text @faster-tax
                               :go-test (fn [_] {:exit 0 :out "" :err ""})})]
        (is (= 1 (:code r)))
        (is (= before (baseline/load root)))))
    (testing "the next run still selects what could fail"
      (is (= 4 (asked-count (go-run root [] {:new-text @faster-tax})))))))

(deftest a-module-that-does-not-compile-is-not-green
  (let [{:keys [root] :as shop} (shop/copy!)
        builds (atom 0)
        broken {:go-build (fn [_] (swap! builds inc)
                            {:exit 1 :out "" :err "# shop-go/cmd/shop\ncmd/shop/main.go:3:1: broken\n"})}
        sound {:go-build (fn [_] (swap! builds inc) {:exit 0 :out "" :err ""})}
        silent (fn [args stub] (binding [*err* (java.io.StringWriter.)] (go-run root args stub)))]
    (testing "on the first run"
      (let [r (silent [] broken)]
        (is (= 1 (:code r)))
        (is (= 9 (asked-count r)) "the tests run all the same")
        (is (nil? (baseline/load root))))
      (is (= 0 (:code (go-run root [] sound))))
      (is (= 2 @builds)))
    (testing "nothing changed since the record: no build"
      (is (= 0 (:code (silent [] broken))))
      (is (= 2 @builds)))
    (testing "a change outside every selected package"
      (let [before (baseline/load root)]
        (shop/put-file! root "cmd/shop/main.go" "package main\n\nfunc main() { x := 1 }\n")
        (let [r (silent [] broken)]
          (is (= [1 {"shop-go/report" ["TestReceiptComputed"]}] [(:code r) (:asked r)])
              "only the test that runs on every change")
          (is (= before (baseline/load root))))
        (is (= 1 (:code (silent ["--since" "HEAD"] broken))))
        (is (= 0 (:code (silent ["--plan"] broken))) "a plan builds nothing")
        (is (= 4 @builds))))
    (testing "other tags are another build"
      (is (= 0 (:code (go-run root [] sound))))
      (is (= 1 (:code (silent ["--tags" "integration"] broken)))))))

(deftest only-the-tree-that-was-analysed-is-recorded
  (let [{:keys [root files]} (shop/copy!)
        err (java.io.StringWriter.)
        saves (fn [text]
                {:go-test (fn [argv]
                            (shop/put-file! root "price/price.go" text)
                            {:exit 0 :out (shop/go-test-json argv) :err ""})})]
    (testing "a file changed while the tests ran: green, not recorded, and it says so"
      (is (= 0 (:code (binding [*err* err] (go-run root [] (saves (str (files "price/price.go") "// more\n")))))))
      (is (nil? (baseline/load root)))
      (is (= "murmuration: this run is not recorded, files changed while it ran: price/price.go\n" (str err))))
    (testing "the same text saved again is no change"
      (is (= 0 (:code (go-run root [] (saves (str (files "price/price.go") "// more\n"))))))
      (is (= (baseline/current-tree root) (:tree (baseline/load root)))))
    (testing "what the tree does not show counts too: the target of a symbolic link"
      (let [target (io/file (shop/temp-dir "murmuration-go-link") "t")
            {:keys [root]} (shop/copy!)
            err (java.io.StringWriter.)]
        (spit target "one")
        (Files/createSymbolicLink (.toPath (io/file root "link")) (.toPath target) (make-array FileAttribute 0))
        (shop/git! root "add" "link")
        (is (= 0 (:code (binding [*err* err]
                          (go-run root [] {:go-test (fn [argv]
                                                      (spit target "another text")
                                                      {:exit 0 :out (shop/go-test-json argv) :err ""})})))))
        (is (nil? (baseline/load root)))
        (is (str/includes? (str err) "not recorded, the baseline links changed"))))
    (testing "record! writes the state it is given, not the tree of now"
      (let [st (baseline/load root)]
        (shop/put-file! root "price/price.go" (files "price/price.go"))
        (last-run/record! root st)
        (is (= (:tree st) (:tree (baseline/load root))))
        (is (not= (:tree st) (baseline/current-tree root)))))))

(deftest a-file-put-aside-may-change-while-the-tests-run
  (let [writes (fn [root path]
                 (let [n (atom 0)
                       err (java.io.StringWriter.)
                       go #(binding [*err* err]
                             (go-run root [] {:go-test (fn [argv]
                                                         (shop/put-file! root path (str (swap! n inc)))
                                                         {:exit 0 :out (shop/go-test-json argv) :err ""})}))]
                   [(go) (go) (str err)]))
        aside (fn [& paths] (shop/copy! {"murmuration.edn" (pr-str {:aside (vec paths)})}))]
    (doseq [[named path] {"run.log" "run.log" "out/" "out/run.log"}]
      (testing (str named ": recorded, and the next run takes only what reads files")
        (let [{:keys [root]} (aside named)
              [r again err] (writes root path)]
          (is (= [0 9] [(:code r) (asked-count r)]))
          (is (= [0 {"shop-go/report" ["TestReceiptComputed"]}] ((juxt :code :asked) again)))
          (is (= "" err)))))
    (testing "not for a file that a test reads, or that the build reads"
      (doseq [path ["report/testdata/receipt.txt" "vendor/x/x.go"]]
        (let [{:keys [root]} (aside path)
              [r _ err] (writes root path)]
          (is (= 0 (:code r)))
          (is (nil? (baseline/load root)))
          (is (str/includes? err (str "files changed while it ran: " path))))))))

(deftest an-ignored-file-that-is-gone-runs-everything
  (let [gone-line "everything runs: files that git ignores are new, changed or gone since the last green run: "
        quiet (fn [root args stub] (binding [*err* (java.io.StringWriter.)] (go-run root args stub)))]
    (doseq [path ["price/gen.go" "price/gen_test.go" "price/gen.s" "vendor/x/x.go"]]
      (testing path
        (let [{:keys [root]} (shop/copy! {".gitignore" (str path "\n")})
              file (io/file root path)]
          (shop/put-file! root path "one")
          (is (= 0 (:code (go-run root [] {}))))
          (is (= [path] (keys (:ignored (baseline/load root)))) "the record holds it")
          (is (= [0 {}] ((juxt :code :asked) (go-run root [] {}))) "nothing changed")
          (testing "changed, and the graph of now does not show it"
            (spit file "two")
            (is (str/includes? (:printed (go-run root ["--plan"] {})) (str gone-line path "\n"))))
          (testing "gone, until a run is green"
            (io/delete-file file)
            (let [r (quiet root [] {:go-build (constantly {:exit 1 :out "" :err "undefined: G\n"})})]
              (is (= [1 9] [(:code r) (asked-count r)]))
              (is (str/includes? (:printed r) (str gone-line path "\n"))))
            (is (= 9 (asked-count (go-run root [] {}))))
            (is (= {} (:asked (go-run root [] {}))))))))
    (testing "many of them are counted, not listed"
      (let [{:keys [root]} (shop/copy! {".gitignore" "gen*.go\n"})
            paths (for [i (range 8)] (str "price/gen" i ".go"))]
        (doseq [p paths] (shop/put-file! root p "package price\n"))
        (go-run root [] {})
        (doseq [p paths] (io/delete-file (io/file root p)))
        (is (str/includes? (:printed (go-run root ["--plan"] {})) "price/gen4.go, and 3 more\n"))))
    (testing "one that is new, unless :aside names it and the build does not read it"
      (doseq [[path aside counts?] [["price/gen.s" [] true]
                                    ["vendor/x/x.go" ["vendor/"] true]
                                    ["node_modules/x/x.go" [] true]
                                    ["node_modules/x/x.go" ["node_modules/"] false]]]
        (testing (str path " " aside)
          (let [{:keys [root]} (shop/copy! {".gitignore" (str path "\n")
                                            "murmuration.edn" (pr-str {:aside aside})})]
            (go-run root [] {})
            (shop/put-file! root path "one")
            (let [r (go-run root [] {})]
              (is (= [0 (if counts? 9 0)] [(:code r) (asked-count r)]))
              (is (= counts? (str/includes? (:printed r) (str gone-line path "\n")))))
            (is (= {} (:asked (go-run root [] {}))))))))
    (testing "a file that no build and no test reads does not count"
      (let [{:keys [root]} (shop/copy! {".gitignore" "*.log\n_old/\n"})]
        (doseq [p ["run.log" "_old/a.go"]] (shop/put-file! root p "x"))
        (go-run root [] {})
        (is (= {} (:ignored (baseline/load root))))))))

(deftest a-skipped-test-is-selected-again
  (let [{:keys [root] :as shop} (shop/copy!)
        skipping {:go-test (fn [argv] {:exit 0 :out (shop/go-test-json argv :skip ["TestLineTotal"]) :err ""})}
        again {"shop-go/price" ["TestLineTotal"]}]
    (is (= 0 (:code (go-run root [] skipping))) "a skip is not a failure")
    (testing "the record names it"
      (is (= ["shop-go/price.TestLineTotal"] (:skipped (baseline/load root)))))
    (testing "the plan selects it with no edit, and says why"
      (let [r (go-run root ["--plan"] {})]
        (is (str/includes? (:printed r) "0 changed files, 1 test to run, 8 skipped"))
        (is (str/includes? (:printed r) "shop-go/price.TestLineTotal (skipped itself in the last green run)")))
      (let [data (edn/read-string (:printed (go-run root ["--plan" "--format" "edn"] {})))]
        (is (= [{:package "shop-go/price" :tests ["TestLineTotal"]
                 :why {"TestLineTotal" "skipped itself in the last green run"}}]
               (:packages data)))
        (is (= 8 (:skipped data)))))
    (testing "it runs for as long as it skips itself"
      (is (= again (:asked (go-run root [] skipping))))
      (is (= again (:asked (go-run root [] skipping)))))
    (testing "an edit elsewhere takes it along"
      (edit-tax! shop)
      (is (= ["TestLineTotal" "TestWithTax"]
             (get-in (go-run root [] (assoc skipping :new-text @faster-tax)) [:asked "shop-go/price"]))))
    (testing "a skipped test proves nothing about a named revision either"
      (is (= ["TestLineTotal" "TestWithTax"]
             (get-in (go-run root ["--since" "HEAD"] {:new-text @faster-tax}) [:asked "shop-go/price"]))))
    (testing "once it ran, nothing is left"
      (is (= again (:asked (go-run root [] {}))))
      (is (= [] (:skipped (baseline/load root))))
      (is (= {} (:asked (go-run root [] {})))))
    (testing "a recorded name that is no test any more is dropped"
      (baseline/save! root (assoc (baseline/load root) :skipped ["shop-go/price.TestGone"]))
      (is (= [0 {}] ((juxt :code :asked) (go-run root [] {})))))))

(deftest a-green-run-that-cannot-be-recorded-is-still-green
  (let [{:keys [root]} (shop/copy!)
        err (java.io.StringWriter.)]
    (with-redefs [baseline/save! (fn [& _] (throw (java.io.IOException. "read-only\nfile system")))]
      (binding [*err* err]
        (is (= 0 (:code (go-run root [] {}))))))
    (is (str/includes? (str err) "the green run could not be recorded: read-only file system"))))

(deftest a-run-against-a-named-revision-is-not-recorded
  (let [{:keys [root] :as shop} (shop/copy!)]
    (edit-tax! shop)
    (is (= 4 (asked-count (go-run root ["--since" "HEAD"] {:new-text @faster-tax})))
        "murmuration cannot know that the tests passed at that revision")
    (is (nil? (baseline/load root)))))

(deftest a-difference-in-what-go-test-depends-on-runs-everything
  (let [recorded (fn [edn]
                   (let [{:keys [root]} (shop/copy! {"murmuration.edn" (pr-str edn)})]
                     (go-run root [] {})
                     root))
        differs (fn [root change]
                  (baseline/save! root (merge (baseline/load root) change)))]
    (testing "the go flags"
      (let [root (recorded {:go-flags ["-count=1"]})]
        (is (= {} (:asked (go-run root [] {}))) "the same flags and no edit: nothing runs")
        (differs root {:go-flags ["-short"]})
        (let [r (go-run root [] {})]
          (is (= 9 (asked-count r)))
          (is (str/includes? (:printed r) "the baseline go flags changed: +go-flag -count=1, -go-flag -short")))
        (is (= {} (:asked (go-run root [] {}))) "that run was recorded with the flags of now")))
    (testing "the order of the go flags"
      (let [root (recorded {:go-flags ["-short" "-race"]})]
        (differs root {:go-flags ["-race" "-short"]})
        (is (str/includes? (:printed (go-run root [] {})) "the baseline go flags changed: another order"))))
    (testing "the go version"
      (let [root (recorded {})
            r (go-run root [] {:version "go version go1.28.0 linux/amd64\n"})]
        (is (= 9 (asked-count r)))
        (is (str/includes? (:printed r) "the baseline go version changed: "))
        (is (str/includes? (:printed r) "go1.28.0"))))
    (testing "the version of murmuration"
      (let [root (recorded {})]
        (is (= (baseline/version) (:murmuration (baseline/load root))))
        (differs root {:murmuration "0.0.1"})
        (let [r (go-run root [] {})]
          (is (= 9 (asked-count r)))
          (is (str/includes? (:printed r) "the baseline murmuration changed: 0.0.1 -> ")))))
    (testing "the tags"
      (let [root (recorded {})
            r (go-run root ["--tags" "integration"] {})]
        (is (= 9 (asked-count r)))
        (is (str/includes? (:printed r) "the baseline tags changed: +tag integration"))
        (is (= {} (:asked (go-run root ["--tags" "integration"] {}))))))
    (testing "the key"
      (let [root (recorded {})
            r (go-run root ["--key" "db=1"] {})]
        (is (= 9 (asked-count r)))
        (is (str/includes? (:printed r) "the baseline key changed: +key db=1"))
        (is (= {} (:asked (go-run root ["--key" "db=1"] {}))))))
    (testing "what the git tree cannot show: nested repositories and link targets"
      (let [root (recorded {})]
        (differs root {:links "other"})
        (let [r (go-run root [] {})]
          (is (= 9 (asked-count r)))
          (is (str/includes? (:printed r) "the baseline links changed")))))))

(deftest a-plan-from-the-library-sees-the-go-flags-and-the-go-version
  (let [{:keys [root]} (shop/copy!)
        _ (go-run root [] {})
        st (baseline/load root)
        plan #(shop/with-stub-shell {}
                (fn [] (run/plan {:root root :since (:tree st) :tree (:tree st) :classpath []})))]
    (is (= [] (:run (plan))))
    (baseline/save! root (assoc st :go-version "go version go1.20.0 linux/amd64"))
    (let [found (plan)]
      (is (= 9 (count (:run found))))
      (is (some #(str/includes? % "go1.20.0") (:because found))))))

(deftest a-record-of-another-runner-is-not-a-go-record
  (let [{:keys [root]} (shop/copy!)]
    (baseline/save! root (baseline/state root))
    (let [r (go-run root [] {})]
      (is (= 9 (asked-count r)) "the Clojure tests passed there, the Go tests did not run")
      (is (str/includes? (:printed r) "no green run is recorded yet")))))

(deftest a-record-of-another-directory-says-nothing-about-this-one
  (let [top (shop/temp-dir "murmuration-go-two")
        roots (for [d ["one" "two"]] (io/file top d))]
    (doseq [root roots
            [p text] (shop/files-of shop/shop-go)]
      (shop/put-file! root p text))
    (shop/git! top "init" "-q")
    (shop/git! top "add" ".")
    (shop/git! top "commit" "-q" "-m" "two modules")
    (is (= 0 (:code (go-run (first roots) [] {}))))
    (is (str/includes? (:printed (go-run (second roots) ["--plan"] {}))
                       "0 changed files")
        "the plan of the second module compares with HEAD")
    (is (not (str/includes? (:printed (go-run (second roots) ["--plan"] {})) "everything runs")))
    (is (str/includes? (:printed (go-run (second roots) [] {})) "no green run is recorded yet"))
    (is (= [{} {}] (mapv #(:asked (go-run % [] {})) roots)) "each has its own record")))

(deftest a-go-version-that-cannot-be-read-is-an-error
  (let [{:keys [root]} (shop/copy!)
        state (:state (force (:go run/adapters)))]
    (with-redefs [clojure.java.shell/sh (fn [& _] {:exit 1 :out "" :err "go: no such tool\nchain"})]
      (let [e (try (state root {}) nil (catch Exception e e))]
        (is (= "murmuration: go version failed: go: no such tool chain" (ex-message e)))))
    (with-redefs [clojure.java.shell/sh (fn [& _] (throw (java.io.IOException. "no go")))]
      (let [e (try (state root {}) nil (catch Exception e e))]
        (is (= "murmuration: go version failed: no go" (ex-message e)))))))
