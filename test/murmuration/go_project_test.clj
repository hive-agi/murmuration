(ns murmuration.go-project-test
  "The Go project adapter from the analyzer's recorded JSON of examples/shop-go:
  no go toolchain is needed here. The analyzer program's failure modes are
  tested by standing in for the shell; real go runs live in
  murmuration.go-toolchain-test."
  (:require [cheshire.core :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-project :as go]
            [murmuration.edges :as edges]
            [murmuration.go-shop :as shop]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]
            [clojure.java.io :as io]))

(def fixture-text (slurp "test/fixtures/shop-go-graph.json"))

(defn fixture-graph []
  (go/->graph (go/parse-json fixture-text)))

(defn- by-id [g id] (some #(when (= id (:id %)) %) (:subjects g)))

(defn- selected-when [g id]
  (get-in (graph/select g {:rev 1 :deltas [{:id id :old-body "a" :new-body "b"}]}
                        (edges/test-ids g))
          [:value :selected]))

(deftest the-recorded-json-becomes-a-valid-graph
  (let [g (fixture-graph)]
    (is (edges/valid-graph? g))
    (is (= "go" (:lang g)))
    (is (= (get (json/parse-string fixture-text false) "bounds") (:bounds g))
        "bounds pass through unchanged, package paths as strings")
    (is (= ["shop-go/cart.test" "shop-go/price.test" "shop-go/report.test"]
           (sort (keys (:bounds g)))))
    (is (not (edges/affects-all? g)))
    (is (= 9 (count (edges/test-ids g))))
    (is (every? (fn [s] (str/ends-with? (str (:module s)) ".test"))
                (filter #(subject/test? %) (:subjects g)))
        "every test subject carries the test binary module P.test")
    (testing "interface and body texts are hashed, not kept"
      (let [s (by-id g "go:shop-go/price.WithTax")
            raw (some #(when (= "go:shop-go/price.WithTax" (:id %)) %)
                      (:subjects (json/parse-string fixture-text true)))]
        (is (= :definition (:kind s)))
        (is (= "shop-go/price" (:module s)))
        (is (= (subject/interface-hash (:interface raw)) (:interface-hash s)))
        (is (= (subject/body-hash (:body raw)) (:body-hash s)))
        (is (not (contains? s :interface)))
        (is (not (contains? s :body)))))
    (testing "file subjects keep their hashed body"
      (let [s (by-id g "file:report/testdata/receipt.txt")]
        (is (= :file (:kind s)))
        (is (str/starts-with? (:body-hash s) "b:"))))))

(deftest edges-keep-their-kinds
  (let [g (fixture-graph)
        e (first (filter #(and (= "go:shop-go/cart.Cart.Total" (:from %))
                               (= "go:shop-go/price.WithTax" (:to %)))
                         (:edges g)))]
    (is (= :uses (:kind e)))
    (is (= :body (:on e)))
    (is (= :analysis (:source e)))
    (is (= :seen (:confidence e)))
    (is (some #(and (= "*" (:from %)) (= "file:go.mod" (:to %)) (= :affects-all (:kind %)))
              (:edges g)))))

(deftest selection-on-the-recorded-graph
  (let [g (fixture-graph)]
    (testing "a change of WithTax selects the tests whose binary links it"
      (is (= #{"test:go:shop-go/price.TestWithTax"
               "test:go:shop-go/cart.TestTotal"
               "test:go:shop-go/report_test.TestRender"
               "test:go:shop-go/report_test.TestReceiptComputed"}
             (selected-when g "go:shop-go/price.WithTax"))))
    (testing "a method reached only through its interface selects the interface's test and the always-moved one"
      (is (= #{"test:go:shop-go/price.TestDiscount"
               "test:go:shop-go/report_test.TestReceiptComputed"}
             (selected-when g "go:shop-go/price.FlatOff.Off"))))
    (testing "a testdata file moves the test that reads it and the always-moved ones"
      (is (= #{"test:go:shop-go/report_test.TestReceiptLiteral"
               "test:go:shop-go/report_test.TestReceiptComputed"}
             (selected-when g "file:report/testdata/receipt.txt"))))
    (testing "go.mod moves everything"
      (is (= (set (edges/test-ids g))
             (selected-when g "file:go.mod"))))
    (testing "why agrees with select on the same change"
      (let [change {:rev 1 :deltas [{:id "go:shop-go/price.WithTax"
                                     :old-body "a" :new-body "b"}]}
            sel (get-in (graph/select g change (edges/test-ids g)) [:value :selected])
            explained (set (filter #(some? (graph/why g change %)) (edges/test-ids g)))]
        (is (= sel explained))))))

(deftest settings-come-from-murmuration-edn
  (testing "defaults: tags, analyzer, aside, key and the go flags"
    (is (= {:tags [] :analyzer ["murmuration-go"] :aside [] :key [] :go-flags []}
           ((:settings go/adapter) "." nil)))
    (is (= ["."] ((:dirs go/adapter) ((:settings go/adapter) "." nil)))))
  (testing "values from murmuration.edn; :packages is not a setting here"
    (let [s ((:settings go/adapter) "." {:tags [:integration "firebird"]
                                         :packages ["./price" "./cart"]
                                         :go-flags ["-count=1" "-short"]
                                         :analyzer ["/opt/bin/murmuration-go" "--fast"]
                                         :aside ["VERSION"]
                                         :key ["db=abc" "go=1.27"]})]
      (is (= ["integration" "firebird"] (:tags s)))
      (is (= ["/opt/bin/murmuration-go" "--fast"] (:analyzer s)))
      (is (= ["VERSION"] (:aside s)))
      (is (= ["db=abc" "go=1.27"] (:key s)))
      (is (= ["-count=1" "-short"] (:go-flags s)))
      (is (not (contains? s :packages)))))
  (testing "the source predicate: .go files outside vendor"
    (let [source? (:source? go/adapter)]
      (is (true? (source? "price/price.go")))
      (is (true? (source? "main.go")))
      (is (false? (source? "go.mod")))
      (is (false? (source? "price/price_test.go.bak")))
      (is (false? (source? "vendor/example.com/x/y.go")))
      (is (false? (source? "internal/vendor/y.go")))))
  (testing "a test subject becomes a symbol package.TestName, no Clojure namespace split"
    (let [test-name (:test-name go/adapter)
          s (test-name {:module "shop-go/price.test" :name "TestWithTax"})]
      (is (= "shop-go/price.TestWithTax" (str s)))
      (is (nil? (namespace s)))
      (is (= "shop-go/report.TestRender"
             (str (test-name {:module "shop-go/report.test" :name "TestRender"})))))))

(deftest go-flags-that-change-the-build
  (let [settings #((:settings go/adapter) "." {:go-flags %})
        refusal #(try (settings %) nil (catch Exception e (ex-message e)))]
    (testing "a flag that the analyzer does not see is refused with one line"
      (is (= "murmuration: -tags cannot stand in :go-flags of murmuration.edn: name the build tags in :tags"
             (refusal ["-short" "-tags=integration"])
             (refusal ["--tags" "integration"])))
      (doseq [flag ["-mod=mod" "-modfile=other.mod" "-compiler=gccgo"]]
        (is (str/includes? (str (refusal [flag])) "GOFLAGS") flag))
      (is (str/includes? (str (refusal ["-overlay" "o.json"])) "reads the files themselves"))
      (is (str/includes? (str (refusal ["-coverprofile=c.out"])) "each package would overwrite the file")))
    (testing "what follows -args goes to the test binary"
      (is (nil? (refusal ["-args" "-tags=x"]))))
    (testing "-race, -msan and -asan set a build tag, which the analyzer gets"
      (let [tags (fn [edn]
                   (let [seen (atom nil)]
                     (with-redefs [shell/sh (fn [& args]
                                              (reset! seen (second (drop-while #(not= "-tags" %) args)))
                                              {:exit 0 :out fixture-text :err ""})]
                       ((:analyze go/adapter) {:root "/repo" :settings ((:settings go/adapter) "." edn)}))
                     @seen))]
        (is (= "race" (tags {:go-flags ["-race"]})))
        (is (= "a,race" (tags {:tags ["a" "race"] :go-flags ["-race=true"]})))
        (is (= "msan" (tags {:go-flags ["--msan"]})))
        (is (= "asan" (tags {:go-flags ["-asan"]})))
        (is (= "" (tags {:go-flags ["-race" "-race=false" "-args" "-race"]})))))
    (testing "the tags of the run stay those of the settings"
      (is (= [] (:tags (settings ["-race"])))))))

(defn- json-lines
  "JSON event lines, one per map, as go test -json prints them."
  [& events]
  (str (str/join "\n" (map json/generate-string events)) "\n"))

(defn- ran-events
  "The -json events of a package whose top-level tests `names` ran and
  passed."
  [pkg names]
  (concat (mapcat (fn [n]
                    [{:Action "run" :Package pkg :Test n}
                     {:Action "pass" :Package pkg :Test n}])
                  names)
          [{:Action "pass" :Package pkg}]))

(deftest run-tests-groups-selected-tests-by-package
  (testing "one go test -json call per package, flags unchanged, tags and anchored -run"
    (let [calls (atom [])
          outputs {"shop-go/price" (apply json-lines
                                         (ran-events "shop-go/price"
                                                     ["TestWithTax" "TestLineTotal" "FuzzWithTax"
                                                      "ExampleLineTotal"]))
                   "shop-go/report" (apply json-lines (ran-events "shop-go/report" ["TestRender"]))}]
      (with-redefs [shell/sh (fn [& args]
                               (let [argv (vec (take-while #(not (keyword? %)) args))
                                     kv (apply hash-map (drop (count argv) args))]
                                 (swap! calls conj {:argv argv :dir (:dir kv)})
                                 {:exit 0 :out (get outputs (shop/asked-package argv) "") :err ""}))]
        (let [result ((:run-tests go/adapter)
                      {:root "/repo"
                       :settings {:go-flags ["-count=2" "-short"]
                                  :tags ["integration" "firebird"]}
                       :names [(symbol nil "shop-go/price.TestWithTax")
                               (symbol nil "shop-go/price.TestLineTotal")
                               (symbol nil "shop-go/price.FuzzWithTax")
                               (symbol nil "shop-go/price.ExampleLineTotal")
                               (symbol nil "shop-go/report.TestRender")]
                       :plan {}})]
          (is (true? (:ok? result)))
          (is (= [{:argv ["go" "test" "-json" "-count=1" "-tags" "integration,firebird"
                          "-run" "^(ExampleLineTotal|FuzzWithTax|TestLineTotal|TestWithTax)$"
                          "shop-go/price" "-count=2" "-short"]
                   :dir "/repo"}
                  {:argv ["go" "test" "-json" "-count=1" "-tags" "integration,firebird"
                          "-run" "^(TestRender)$"
                          "shop-go/report" "-count=2" "-short"]
                   :dir "/repo"}]
                 @calls))))))
  (testing "an empty selection calls go not at all"
    (let [called (atom 0)]
      (with-redefs [shell/sh (fn [& _] (swap! called inc) {:exit 0 :out "" :err ""})]
        (is (true? (:ok? ((:run-tests go/adapter)
                          {:root "/repo" :settings {:go-flags [] :tags []}
                           :names [] :plan {}}))))
        (is (zero? @called)))))
  (testing "no tags is no -tags, so one in GOFLAGS counts for go test as for the analyzer"
    (let [calls (atom [])]
      (with-redefs [shell/sh (fn [& args]
                               (swap! calls conj (vec (take-while #(not (keyword? %)) args)))
                               {:exit 0 :out (apply json-lines (ran-events "shop-go/cart" ["TestTotal"]))
                                :err ""})]
        (is (true? (:ok? ((:run-tests go/adapter)
                          {:root "/repo" :settings {:go-flags [] :tags []}
                           :names [(symbol nil "shop-go/cart.TestTotal")] :plan {}}))))
        (is (= [["go" "test" "-json" "-count=1" "-run" "^(TestTotal)$" "shop-go/cart"]]
               @calls)))))
  (testing "a non-zero exit makes the run fail and the output is passed through"
    (let [result (atom nil)
          printed (with-out-str
                    (with-redefs [shell/sh (fn [& _]
                                             {:exit 1
                                              :out (json-lines {:Action "run" :Package "shop-go/cart"
                                                                :Test "TestTotal"}
                                                               {:Action "output" :Package "shop-go/cart"
                                                                :Test "TestTotal"
                                                                :Output "--- FAIL: TestTotal (0.00s)\n"}
                                                               {:Action "fail" :Package "shop-go/cart"
                                                                :Test "TestTotal"})
                                              :err ""})]
                      (reset! result ((:run-tests go/adapter)
                                      {:root "/repo" :settings {:go-flags [] :tags []}
                                       :names [(symbol nil "shop-go/cart.TestTotal")]
                                       :plan {}}))))]
      (is (false? (:ok? @result)))
      (is (str/includes? printed "--- FAIL: TestTotal (0.00s)")))))

(defn- run-with-outputs
  "Call the adapter's :run-tests for `names` with the shell answering `outputs`
  (package -> {:exit :out :err}); returns the result and what was printed."
  [names outputs]
  (let [printed (atom "")]
    (with-redefs [shell/sh (fn [& args]
                             (let [argv (vec (take-while #(not (keyword? %)) args))]
                               (get outputs (shop/asked-package argv) {:exit 0 :out "" :err ""})))]
      (let [r (atom nil)]
        (reset! printed
                (with-out-str
                  (reset! r ((:run-tests go/adapter)
                             {:root "/repo" :settings {:go-flags [] :tags []}
                              :names names :plan {}}))))
        {:result @r :printed @printed}))))

(deftest run-tests-reports-a-selected-test-that-did-not-run
  (testing "a wrong -run pattern or no tests run: exit 0, the test never ran"
    (let [{:keys [result printed]}
          (run-with-outputs [(symbol nil "shop-go/price.TestWithTax")]
                            {"shop-go/price" {:exit 0
                                              :out (json-lines {:Action "start" :Package "shop-go/price"}
                                                               {:Action "output" :Package "shop-go/price"
                                                                :Output "testing: warning: no tests to run\n"}
                                                               {:Action "pass" :Package "shop-go/price"})
                                              :err ""}})]
      (is (false? (:ok? result)))
      (is (= ["shop-go/price.TestWithTax"] (mapv str (:missing result)))
          "the missing test is named")
      (is (str/includes? (:error result) "shop-go/price.TestWithTax")
          "the error names the test that did not run")
      (is (str/includes? printed "no tests to run")
          "go test output is passed through")))
  (testing "a build failure fails the run and names every test that did not run"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/price.TestWithTax")
                             (symbol nil "shop-go/price.TestLineTotal")]
                            {"shop-go/price" {:exit 1
                                              :out (json-lines {:Action "build-fail" :ImportPath "shop-go/price [shop-go/price.test]"}
                                                               {:Action "fail" :Package "shop-go/price"
                                                                :FailedBuild "shop-go/price [shop-go/price.test]"})
                                              :err ""}})]
      (is (false? (:ok? result)))
      (is (= #{"shop-go/price.TestWithTax" "shop-go/price.TestLineTotal"}
             (set (map str (:missing result)))))))
  (testing "a panic ends the binary, so later selected tests of the package count as not run"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")
                             (symbol nil "shop-go/cart.TestPanicMe")
                             (symbol nil "shop-go/cart.TestAfterPanic")]
                            {"shop-go/cart" {:exit 1
                                             :out (json-lines
                                                   {:Action "run" :Package "shop-go/cart" :Test "TestTotal"}
                                                   {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"}
                                                   {:Action "run" :Package "shop-go/cart" :Test "TestPanicMe"}
                                                   {:Action "fail" :Package "shop-go/cart" :Test "TestPanicMe"}
                                                   {:Action "fail" :Package "shop-go/cart"})
                                             :err ""}})]
      (is (false? (:ok? result)))
      (is (= ["shop-go/cart.TestAfterPanic"] (mapv str (:missing result)))
          "only the test after the panic is missing; the one that ran and failed is not")))
  (testing "a skipped test has run and passed for the exit code, and is reported skipped"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")
                             (symbol nil "shop-go/cart.TestSkipMe")]
                            {"shop-go/cart" {:exit 0
                                             :out (json-lines
                                                   {:Action "run" :Package "shop-go/cart" :Test "TestTotal"}
                                                   {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"}
                                                   {:Action "run" :Package "shop-go/cart" :Test "TestSkipMe"}
                                                   {:Action "skip" :Package "shop-go/cart" :Test "TestSkipMe"}
                                                   {:Action "pass" :Package "shop-go/cart"})
                                             :err ""}})]
      (is (true? (:ok? result)))
      (is (= ["shop-go/cart.TestSkipMe"] (mapv str (:skipped result)))
          "a skipped test is reported so the baseline keeps it selected")
      (is (= [] (:missing result)))))
  (testing "a test that reported run and then could not run is missing"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                            {"shop-go/cart" {:exit 0
                                             :out (json-lines {:Action "run" :Package "shop-go/cart" :Test "TestTotal"})
                                             :err ""}})]
      (is (false? (:ok? result)))
      (is (= ["shop-go/cart.TestTotal"] (mapv str (:missing result)))))))

(deftest a-subtest-does-not-stand-for-its-test
  (testing "a subtest that passed does not say that its test finished"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                            {"shop-go/cart" {:exit 0
                                             :out (json-lines
                                                   {:Action "run" :Package "shop-go/cart" :Test "TestTotal"}
                                                   {:Action "pass" :Package "shop-go/cart" :Test "TestTotal/one"})
                                             :err ""}})]
      (is (false? (:ok? result)))
      (is (= ["shop-go/cart.TestTotal"] (:missing result)))))
  (testing "a subtest that was skipped proves nothing either, so its test counts as skipped"
    (let [{:keys [result]}
          (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                            {"shop-go/cart" {:exit 0
                                             :out (json-lines
                                                   {:Action "skip" :Package "shop-go/cart" :Test "TestTotal/one"}
                                                   {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"})
                                             :err ""}})]
      (is (true? (:ok? result)))
      (is (= ["shop-go/cart.TestTotal"] (:skipped result))))))

(deftest a-failed-test-is-a-failure-whatever-the-exit-code
  (let [fails (fn [& events]
                (:result (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                                           {"shop-go/cart" {:exit 0 :out (apply json-lines events) :err ""}})))]
    (testing "TestMain leaves with 0 after a failed test"
      (let [result (fails {:Action "fail" :Package "shop-go/cart" :Test "TestTotal"}
                          {:Action "pass" :Package "shop-go/cart"})]
        (is (false? (:ok? result)))
        (is (= ["shop-go/cart.TestTotal"] (:failed result)))
        (is (= [] (:missing result)) "it did run")
        (is (str/includes? (:error result) "shop-go/cart.TestTotal"))))
    (testing "with -count=2 a pass does not cover a failure"
      (is (false? (:ok? (fails {:Action "fail" :Package "shop-go/cart" :Test "TestTotal"}
                               {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"})))))
    (testing "a fail event of another package"
      (is (false? (:ok? (fails {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"}
                               {:Action "fail" :Package "shop-go/price"})))))
    (testing "a failed package without a failed test"
      (is (false? (:ok? (fails {:Action "pass" :Package "shop-go/cart" :Test "TestTotal"}
                               {:Action "fail" :Package "shop-go/cart"})))))))

(deftest only-events-of-the-package-asked-for-count
  (let [{:keys [result]}
        (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                          {"shop-go/cart" {:exit 0 :err ""
                                           :out (json-lines {:Action "pass" :Package "shop-go" :Test "TestTotal"}
                                                            {:Action "skip" :Package "shop-go" :Test "TestOther"})}})]
    (is (false? (:ok? result)))
    (is (= ["shop-go/cart.TestTotal"] (:missing result)))
    (is (= [] (:skipped result)))))

(deftest an-example-that-go-only-compiles-is-not-a-missing-test
  (let [run (fn [entries]
              (let [result (atom nil)]
                (with-redefs [shell/sh (fn [& _]
                                         {:exit 0 :err ""
                                          :out (apply json-lines (ran-events "shop-go/price" ["TestWithTax"]))})]
                  (binding [*err* (java.io.StringWriter.)]
                    (with-out-str
                      (reset! result
                              ((:run-tests go/adapter)
                               {:root "/repo" :settings {:go-flags [] :tags []}
                                :plan {:run entries}
                                :names (map :ns entries)})))))
                @result))
        entry (fn [t & [only-compiled?]]
                (cond-> {:ns (symbol nil (str "shop-go/price." t))}
                  only-compiled? (assoc :only-compiled? true)))]
    (testing "the plan says that an example has no Output comment: it is compiled, never run"
      (let [result (run [(entry "TestWithTax") (entry "ExampleWithTax" true)])]
        (is (true? (:ok? result)))
        (is (= [] (:missing result)))))
    (testing "an example with an Output comment that did not run is missing"
      (let [result (run [(entry "TestWithTax") (entry "ExampleWithTax")])]
        (is (false? (:ok? result)))
        (is (= ["shop-go/price.ExampleWithTax"] (:missing result)))))
    (testing "the same name in the package and in its external test package: one of them has to run"
      (is (= ["shop-go/price.ExampleWithTax"]
             (:missing (run [(entry "TestWithTax") (entry "ExampleWithTax" true) (entry "ExampleWithTax")])))))
    (testing "the analyzer's mark reaches the plan"
      (let [marked (update (json/parse-string fixture-text false) "subjects"
                           (partial mapv #(cond-> % (= "TestWithTax" (get % "name")) (assoc "compiled_only" true))))
            only? (:only-compiled? go/adapter)
            named (fn [g n] (some #(when (= n (:name %)) %) (:subjects g)))
            g (go/->graph (go/parse-json (json/generate-string marked)))]
        (is (edges/valid-graph? g))
        (is (true? (only? (named g "TestWithTax"))))
        (is (false? (only? (named g "TestLineTotal"))))))))

(deftest the-output-of-go-test-reads-as-go-test-prints-it
  (let [{:keys [printed]}
        (run-with-outputs [(symbol nil "shop-go/cart.TestTotal")]
                          {"shop-go/cart" {:exit 1
                                           :out (str "not json\n"
                                                     (json-lines
                                                      {:Action "run" :Package "shop-go/cart" :Test "TestTotal"}
                                                      {:Action "output" :Package "shop-go/cart" :Test "TestTotal"
                                                       :Output "    cart_test.go:12: got \"1\"\n"}
                                                      {:Action "build-output" :ImportPath "shop-go/cart"
                                                       :Output "cart.go:3: undefined: x\n"}
                                                      {:Action "fail" :Package "shop-go/cart" :Test "TestTotal"}))
                                           :err ""}})]
    (is (= "not json\n    cart_test.go:12: got \"1\"\ncart.go:3: undefined: x\n" printed)
        "the text of the events, and a line that is no event as it is")))

(deftest a-go-path-whose-canonical-file-lies-outside-root-is-unknown
  (let [outside (.toFile (java.nio.file.Files/createTempDirectory
                          "murmuration-go-outside" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (.toFile (java.nio.file.Files/createTempDirectory
                       "murmuration-go-root" (make-array java.nio.file.attribute.FileAttribute 0)))
        real (io/file outside "real.go")
        _ (spit real "package x\n")
        link (io/file root "linked.go")
        _ (java.nio.file.Files/createSymbolicLink (.toPath link) (.toPath real)
                                                 (make-array java.nio.file.attribute.FileAttribute 0))]
    (is (false? (go/analysed? root "linked.go"))
        "a symlink whose canonical file lies outside root is not analysed")
    (is (true? (go/build-input? root "linked.go"))
        "it is unknown, so it runs everything")
    (testing "an inside file is still analysed"
      (let [inner (io/file root "x.go")]
        (spit inner "package x\n")
        (is (true? (go/analysed? root "x.go")))
        (is (false? (go/build-input? root "x.go")))))))

(defn- run-analyze
  "Call the adapter's analyze with `analyzer` settings, with the shell stood in
  by `sh`; answers {:result ... :calls [...]} or the exception."
  [settings sh]
  (let [calls (atom [])
        result (try
                 {:value ((:analyze go/adapter) {:root "/repo" :settings settings})}
                 (catch Exception e {:error e}))]
    (reset! calls (atom calls))
    result))

(deftest analyze-runs-the-program-with-dir-and-tags
  (let [calls (atom [])
        out (atom fixture-text)]
    (with-redefs [shell/sh (fn [& args]
                             (swap! calls conj args)
                             {:exit 0 :out @out :err ""})]
      (testing "default analyzer, -dir and -tags"
        (let [g ((:analyze go/adapter) {:root "/repo" :settings {:analyzer ["murmuration-go"]
                                                                 :tags ["a" "b"]}})]
          (is (= [["murmuration-go" "-dir" "/repo" "-tags" "a,b"]] @calls))
          (testing "an old revision may lack files that git ignores, so the analyzer is told"
            ((:analyze go/adapter) {:root "/tmp/old" :old? true :settings {:analyzer ["murmuration-go"] :tags []}})
            (is (= ["murmuration-go" "-dir" "/tmp/old" "-tags" "" "-old"] (last @calls))))
          (is (edges/valid-graph? g))
          (is (= "go" (:lang g)))))
      (testing "no tags means an empty -tags value and a custom command vector is kept"
        (reset! calls [])
        ((:analyze go/adapter) {:root "/repo" :settings {:analyzer ["go" "run" "."] :tags []}})
        (is (= [["go" "run" "." "-dir" "/repo" "-tags" ""]] @calls))))))

(deftest analyze-failures-are-one-clear-line-never-an-empty-graph
  (let [settings {:analyzer ["murmuration-go"] :tags []}]
    (testing "the program is missing"
      (with-redefs [shell/sh (fn [& _] (throw (java.io.IOException. "Cannot run program \"murmuration-go\": error=2")))]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (= ["murmuration: not run, a program is missing: the Go analyzer murmuration-go"
                  (str "  to do: build it, in a checkout of the murmuration you use: cd adapters/go && "
                       "go build -o ~/.local/bin/murmuration-go ., and put it on the PATH or name it in :analyzer")
                  "  Cannot run program \"murmuration-go\": error=2"]
                 (str/split-lines (ex-message e)))))))
    (testing "the program is there and cannot be started"
      (with-redefs [shell/sh (fn [& _] (throw (java.io.IOException. "Cannot run program \"murmuration-go\": error=13,\nPermission denied")))]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (re-find #"could not be run" (ex-message e)))
          (is (not (str/includes? (ex-message e) "\n"))))))
    (testing "a non-zero exit"
      (with-redefs [shell/sh (fn [& _] {:exit 1 :out "" :err "murmuration-go: go.mod not found\n"})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"failed \(exit 1\): murmuration-go: go.mod not found" (ex-message e))))))
    (testing "no output"
      (with-redefs [shell/sh (fn [& _] {:exit 0 :out "  " :err ""})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"printed no output" (ex-message e))))))
    (testing "not valid JSON"
      (with-redefs [shell/sh (fn [& _] {:exit 0 :out "not json" :err ""})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"no valid JSON" (ex-message e))))))
    (testing "valid JSON but not a graph"
      (with-redefs [shell/sh (fn [& _] {:exit 0 :out "{\"format_version\":1}" :err ""})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"no graph" (ex-message e)))
          (is (not (str/includes? (ex-message e) "\n"))))))
    (testing "valid JSON with a graph shape but an invalid edge"
      (with-redefs [shell/sh (fn [& _] {:exit 0
                                       :out (json/generate-string
                                             {:format_version 1 :lang "go"
                                              :subjects [] :edges [{:from "a" :to "b" :kind "nonsense"
                                                                    :on "body" :source "analysis"}]})
                                       :err ""})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"invalid graph" (ex-message e)))
          (is (not (str/includes? (ex-message e) "\n"))))))
    (testing "an empty JSON value"
      (with-redefs [shell/sh (fn [& _] {:exit 0 :out "null" :err ""})]
        (let [e (try ((:analyze go/adapter) {:root "/repo" :settings settings})
                     nil (catch Exception e e))]
          (is (some? e))
          (is (re-find #"no graph" (ex-message e))))))))

(deftest graph-refuses-duplicate-subjects-and-a-test-without-a-subject
  (testing "a duplicate subject id is refused with one clear line"
    (let [data (json/parse-string fixture-text false)
          data (update data "subjects" conj (first (get data "subjects")))
          e (try (go/->graph (go/parse-json (json/generate-string data))) nil
                 (catch Exception e e))]
      (is (some? e))
      (is (re-find #"duplicate subject id" (ex-message e)))
      (is (re-find #"file:go\.mod" (ex-message e)))
      (is (not (str/includes? (ex-message e) "\n")))))
  (testing "a test id without a subject is refused with one clear line"
    (let [data (update (json/parse-string fixture-text false)
                       "tests" conj "test:go:shop-go/price.TestGhost")
          e (try (go/->graph (go/parse-json (json/generate-string data))) nil
                 (catch Exception e e))]
      (is (some? e))
      (is (re-find #"test id without a subject" (ex-message e)))
      (is (re-find #"TestGhost" (ex-message e)))
      (is (not (str/includes? (ex-message e) "\n"))))))

(deftest replace-and-use-brackets-without-a-space-open-a-block
  (let [top (.toFile (java.nio.file.Files/createTempDirectory
                      "murmuration-gowork-nospace" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (io/file top "mods/one")]
    (.mkdirs root)
    (spit (io/file root "go.mod") "module example.com/one\n\ngo 1.24\n")
    (testing "replace( without a space opens a block"
      (spit (io/file root "go.mod")
            "module example.com/one\n\ngo 1.24\n\nreplace(\n\texample.com/other => ../other\n)\n")
      (is (some? (go/outside-build? root {"GOWORK" "off"}))
          "replace( ... ) names ../other outside root"))
    (testing "use( without a space opens a block"
      (spit (io/file root "go.mod") "module example.com/one\n\ngo 1.24\n")
      (spit (io/file root "go.work")
            "go 1.24\n\nuse(\n\t.\n\t../other\n)\n")
      (is (= "go.work" (:because (go/outside-build?
                                 root {"GOWORK" (.getAbsolutePath (io/file root "go.work"))})))
          "use( ... ) in the root's own go.work names ../other outside root"))
    (testing "replace( inside root and use( inside root change nothing"
      (.mkdirs (io/file root "sub"))
      (spit (io/file root "go.mod")
            "module example.com/one\n\ngo 1.24\n\nreplace(\n\texample.com/sub => ./sub\n)\n")
      (spit (io/file root "go.work")
            "go 1.24\n\nuse(\n\t.\n\t./sub\n)\n")
      (is (nil? (go/outside-build? root {"GOWORK" (.getAbsolutePath (io/file root "go.work"))}))))))
