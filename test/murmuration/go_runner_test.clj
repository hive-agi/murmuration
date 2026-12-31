(ns murmuration.go-runner-test
  "Several packages in one go test call: which packages may share a call, and
  what each of them reported. The shell is stood in; the events are those that
  go 1.27 prints for such a call."
  (:require [cheshire.core :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [murmuration.adapter.go-project :as go]
            [murmuration.go-shop :as shop]))

(defn- run-tests
  "The adapter's :run-tests for the tests `selected` (package -> names), with
  `skipped` (the same) in the plan and `answer` (a function of argv) in place of
  go: {:result :calls :out :err}."
  [selected & {:keys [skipped go-flags answer]}]
  (let [calls (atom [])
        err (java.io.StringWriter.)
        result (atom nil)
        symbols (fn [m] (for [[pkg ts] m, t ts] (symbol nil (str pkg "." t))))
        out (with-redefs [shell/sh (fn [& args]
                                     (let [argv (vec (take-while string? args))]
                                       (swap! calls conj argv)
                                       ((or answer (fn [_] {:exit 0 :out "" :err ""})) argv)))]
              (binding [*err* err]
                (with-out-str
                  (reset! result ((:run-tests go/adapter)
                                  {:root "/repo" :settings {:go-flags (vec go-flags) :tags []}
                                   :plan {:skip (vec (symbols skipped))}
                                   :names (symbols selected)})))))]
    {:result @result :calls @calls :out out :err (str err)}))

(defn- events [& lines]
  (str (str/join "\n" (map #(if (string? %) % (json/generate-string %)) lines)) "\n"))

(defn- passed [pkg & tests]
  (concat (for [t tests] {:Action "pass" :Package pkg :Test t}) [{:Action "pass" :Package pkg}]))

(deftest packages-share-a-call
  (testing "go tests them side by side, as it does for ./..."
    (is (= [["go" "test" "-json" "-count=1" "-run" "^(TestA|TestB|TestC)$" "m/a" "m/b" "-short"]]
           (:calls (run-tests {"m/b" ["TestB"] "m/a" ["TestC" "TestA"]} :go-flags ["-short"])))))
  (testing "not when the pattern of one picks a test of the other that is not selected"
    (is (= [["^(TestA)$" "m/a" "m/c"] ["^(TestB)$" "m/b"]]
           (map #(subvec % 5) (:calls (run-tests {"m/a" ["TestA"] "m/b" ["TestB"] "m/c" ["TestA"]}
                                                 :skipped {"m/b" ["TestA"]}))))))
  (testing "a flag that go test takes for one package only"
    (doseq [flags [["-cpuprofile=c.out"] ["-memprofile" "m.out"] ["-test.trace=t"] ["-fuzz=X"]]]
      (is (= [["m/a"] ["m/b"]]
             (map shop/asked-packages (:calls (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]} :go-flags flags))))
          (str flags)))
    (is (= 1 (count (:calls (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                                       :go-flags ["-args" "-cpuprofile=c"])))))))

(def ^:private gen-module
  "package -> test -> selected?, with few names so that packages share them."
  (gen/map (gen/elements (for [i (range 6)] (str "m/p" i)))
           (gen/map (gen/elements (for [i (range 5)] (str "Test" i))) gen/boolean {:min-elements 1})))

(defspec each-selected-test-is-asked-for-once-and-no-other 200
  (prop/for-all [module gen-module]
    (let [those (fn [wanted]
                  (into {} (for [[pkg ts] module
                                 :let [names (vec (sort (for [[t chosen] ts :when (= wanted chosen)] t)))]
                                 :when (seq names)]
                             [pkg names])))
          selected (those true)
          {:keys [calls]} (run-tests selected :skipped (those false))
          runs (for [argv calls, pkg (shop/asked-packages argv)]
                 [pkg (vec (sort (filter (set (keys (get module pkg))) (shop/asked-names argv))))])]
      (and (= (count selected) (count runs))
           (= selected (into {} runs))))))

(deftest each-package-has-its-own-outcome
  (testing "a failed test of one package"
    (let [{:keys [result]}
          (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                     :answer (fn [_] {:exit 1 :err ""
                                      :out (apply events (concat [{:Action "fail" :Package "m/b" :Test "TestB"}]
                                                                 (passed "m/a" "TestA")
                                                                 [{:Action "fail" :Package "m/b"}]))}))]
      (is (= {:ok? false :outcome :failed :failed ["m/b.TestB"] :missing []}
             (select-keys result [:ok? :outcome :failed :missing])))))
  (testing "the same name in two packages: each has to run"
    (let [{:keys [result]}
          (run-tests {"m/a" ["TestA"] "m/b" ["TestA"]}
                     :answer (fn [_] {:exit 0 :err "" :out (apply events (passed "m/a" "TestA"))}))]
      (is (false? (:ok? result)))
      (is (= ["m/b.TestA"] (:missing result)))))
  (testing "a skipped test is named with its own package"
    (let [{:keys [result]}
          (run-tests {"m/a" ["TestA"] "m/b" ["TestA"]}
                     :answer (fn [_] {:exit 0 :err ""
                                      :out (apply events {:Action "skip" :Package "m/b" :Test "TestA"}
                                                  (passed "m/a" "TestA"))}))]
      (is (true? (:ok? result)))
      (is (= ["m/b.TestA"] (:skipped result)))))
  (testing "go leaves with an error and every package passed: not green"
    (let [{:keys [result]}
          (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                     :answer (fn [_] {:exit 1 :err ""
                                      :out (apply events (concat (passed "m/a" "TestA") (passed "m/b" "TestB")))}))]
      (is (false? (:ok? result)))))
  (testing "a package nobody asked for failed: not green"
    (let [{:keys [result]}
          (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                     :answer (fn [_] {:exit 0 :err ""
                                      :out (apply events {:Action "fail" :Package "m"}
                                                  (concat (passed "m/a" "TestA") (passed "m/b" "TestB")))}))]
      (is (false? (:ok? result))))))

(defn- build-output [path & lines]
  (for [l lines] {:ImportPath path :Action "build-output" :Output (str l "\n")}))

(deftest a-package-that-was-not-built-is-told-apart
  (let [missing (concat (build-output "example.invalid/x" "# m/load"
                                      "load/a_test.go:3:20: no required module provides package example.invalid/x; to add it:"
                                      "\tgo get example.invalid/x")
                        [{:Action "fail" :Package "m/load" :FailedBuild "example.invalid/x"}])
        broken (concat (build-output "m/dep" "# m/dep" "dep/d.go:3:23: cannot use \"s\" as int value")
                       [{:Action "fail" :Package "m/bad" :FailedBuild "m/dep"}])
        answer (fn [& groups] (fn [_] {:exit 1 :err "" :out (apply events (apply concat groups))}))]
    (testing "a missing module beside a package that passed: not run"
      (let [{:keys [result err]} (run-tests {"m/a" ["TestA"] "m/load" ["TestL"]}
                                            :answer (answer missing (passed "m/a" "TestA")))]
        (is (= [:not-run ["m/load.TestL"]] ((juxt :outcome :missing) result)))
        (is (str/includes? err "1 of 2 selected tests not run"))))
    (testing "a package that does not compile beside a missing module: red, and each says its own lines"
      (let [{:keys [result err]} (run-tests {"m/bad" ["TestB"] "m/load" ["TestL"]}
                                            :answer (answer missing broken))]
        (is (= :failed (:outcome result)))
        (is (str/includes? err "did not run the selected test: m/bad.TestB\n  # m/dep\n  dep/d.go:3:23: cannot use"))
        (is (str/includes? err "1 of 2 selected tests not run"))))
    (testing "a go that writes it to stderr only"
      (let [{:keys [result]} (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                                        :answer (fn [_] {:exit 1 :out "" :err "go: -race requires cgo\n"}))]
        (is (= [:not-run ["m/a.TestA" "m/b.TestB"]] ((juxt :outcome :missing) result)))))))

(deftest an-error-of-the-project-that-no-package-claims
  (let [no-cc (concat (build-output "runtime/cgo" "# runtime/cgo" "cgo: C compiler \"/nowhere/cc\" not found: exec: \"/nowhere/cc\": stat /nowhere/cc: no such file or directory")
                      [{:Action "fail" :Package "m/b" :FailedBuild "runtime/cgo"}])
        no-module (concat (build-output "m/b" "# m/b" "b/b_test.go:3:8: no required module provides package example.invalid/x; to add it:" "\tgo get example.invalid/x")
                          [{:Action "fail" :Package "m/b" :FailedBuild "m/b"}])]
    (doseq [[what missing said] [["compiler" no-cc "a program is missing: the C compiler /nowhere/cc"]
                                 ["module" no-module "a dependency of the project is missing: no module of go.mod has the package example.invalid/x"]]
            [kind line] {"type error" "d/d.go:5:13: cannot use \"s\" (untyped string constant) as int value in variable declaration"
                         "assembler error" "d/d_amd64.s:2: unrecognized instruction \"NOSUCHOP\""}
            beside? [true false]
            first? [true false]]
      (testing (str what ", " kind (when beside? ", beside a package that passed"))
        (let [broken (build-output "m/d" "# m/d" line)
              {:keys [result err]}
              (run-tests (cond-> {"m/b" ["TestB"]} beside? (assoc "m/p" ["TestP"]))
                         :answer (fn [_] {:exit 1 :err ""
                                          :out (apply events (concat (when first? broken) missing (when-not first? broken)
                                                                     (when beside? (passed "m/p" "TestP"))))}))]
          (is (= [:failed ["m/b.TestB"]] ((juxt :outcome :missing) result)))
          (is (str/includes? err (str "did not run the selected test: m/b.TestB\n  # m/d\n  " line "\n")) "the error is quoted")
          (is (str/includes? err said) "and what is missing is said"))))
    (testing "go names the error of the project, and no package claims what is missing"
      (let [{:keys [result err]}
            (run-tests {"m/b" ["TestB"] "m/p" ["TestP"]}
                       :answer (fn [_] {:exit 1 :err ""
                                        :out (apply events (concat (butlast no-cc) (build-output "m/d" "# m/d" "d/d.go:5:13: undefined: x")
                                                                   [{:Action "fail" :Package "m/b" :FailedBuild "m/d"}]
                                                                   (passed "m/p" "TestP")))}))]
        (is (= :failed (:outcome result)))
        (is (str/includes? err "m/b.TestB\n  # m/d\n  d/d.go:5:13: undefined: x\nmurmuration: "))
        (is (str/includes? err "a program is missing: the C compiler /nowhere/cc"))))
    (testing "a go before 1.24 writes both to stderr: only the error is quoted"
      (let [{:keys [result err]}
            (run-tests {"m/b" ["TestB"] "m/p" ["TestP"]}
                       :answer (fn [_] {:exit 1
                                        :err (str (str/join (map :Output (butlast no-cc))) "# m/d\nd/d.go:5:13: undefined: x\n")
                                        :out (apply events (concat [{:Action "output" :Package "m/b" :Output "FAIL\tm/b [build failed]\n"}
                                                                    {:Action "fail" :Package "m/b"}]
                                                                   (passed "m/p" "TestP")))}))]
        (is (= :failed (:outcome result)))
        (is (str/includes? err "m/b.TestB\n  # m/d\n  d/d.go:5:13: undefined: x\nmurmuration: "))
        (is (str/includes? err "a program is missing: the C compiler /nowhere/cc"))))
    (testing "an unknown error that go names stays one, whatever else is missing"
      (let [{:keys [result err]}
            (run-tests {"m/b" ["TestB"] "m/p" ["TestP"]}
                       :answer (fn [_] {:exit 1 :err ""
                                        :out (apply events (concat (butlast no-cc) (build-output "m/d" "something new")
                                                                   [{:Action "fail" :Package "m/b" :FailedBuild "m/d"}]
                                                                   (passed "m/p" "TestP")))}))]
        (is (= :failed (:outcome result)))
        (is (str/includes? err "m/b.TestB\n  something new\n"))))))

(deftest a-package-that-fails-by-itself-does-not-lack-what-its-neighbour-lacks
  (let [says (fn [pkg text] {:Action "output" :Package pkg :Output (str text "\n")})
        a-left [(says "m/a" "no database") (says "m/a" "exit status 3") (says "m/a" "FAIL\tm/a\t0.003s") {:Action "fail" :Package "m/a"}]
        no-module "# m/b\nb/b_test.go:3:8: no required module provides package example.invalid/x; to add it:\n\tgo get example.invalid/x\n"
        no-cc "# runtime/cgo\ncgo: C compiler \"/nowhere/cc\" not found: exec: \"/nowhere/cc\": stat /nowhere/cc: no such file or directory\n"]
    (doseq [[label err b-left] [["a module, the line of go no event" no-module ["FAIL\tm/b [setup failed]"]]
                                ["the C compiler" no-cc [(says "m/b" "FAIL\tm/b [build failed]") {:Action "fail" :Package "m/b"}]]
                                ["the build output as text" no-module [{:Action "start" :Package "m/b"} (says "m/b" "FAIL\tm/b [setup failed]")
                                                                       {:Action "fail" :Package "m/b" :FailedBuild "m/b"}]]
                                ["go says nothing of the neighbour" no-module []]]]
      (testing label
        (let [{:keys [result err]}
              (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                         :answer (fn [_] {:exit 1 :err err :out (apply events (concat b-left a-left))}))]
          (is (= [:failed ["m/a.TestA" "m/b.TestB"]] ((juxt :outcome :missing) result)))
          (is (str/includes? err "murmuration: go test did not run the selected test: m/a.TestA\nmurmuration: 1 of 2 selected tests not run, "))))
      (testing (str label ", and the neighbour passed")
        (is (= :not-run (:outcome (:result (run-tests {"m/p" ["TestP"] "m/b" ["TestB"]}
                                                      :answer (fn [_] {:exit 1 :err err :out (apply events (concat b-left (passed "m/p" "TestP")))}))))))))))

(deftest what-the-c-tools-say-beside-a-missing-module
  (let [no-module "# m/b\nb/b_test.go:3:8: no required module provides package example.invalid/x; to add it:\n\tgo get example.invalid/x\n"
        not-built (fn [pkg] [{:Action "output" :Package pkg :Output (str "FAIL\t" pkg " [build failed]\n")} {:Action "fail" :Package pkg}])
        run (fn [err & groups]
              (run-tests {"m/b" ["TestB"] "m/k" ["TestK"]}
                         :answer (fn [_] {:exit 1 :err err :out (apply events (apply concat groups))})))]
    (testing "a note of the C compiler is no error"
      (doseq [note ["f.c:1:9: note: '#pragma message: built with care'" "f.c:1:9: warning: unused\nf.c:2:1: note: declared here"]
              err [(str "# m/c\n" note "\n    1 | #pragma message \"built with care\"\n" no-module)
                   (str no-module "# m/c\n" note "\n")]]
        (let [{:keys [result] said :err} (run err (not-built "m/b") (passed "m/k" "TestK"))]
          (is (= [:not-run ["m/b.TestB"]] ((juxt :outcome :missing) result)) said))))
    (testing "a note below an error stays one"
      (is (= :failed (:outcome (:result (run (str "# m/c\nf.c:1:9: error: conflicting types for 'f'\nf.h:1:5: note: previous declaration\n" no-module)
                                          (not-built "m/b") (not-built "m/k")))))))
    (testing "a library that pkg-config does not know, with a go before 1.24"
      (let [lines "# m/c\n# [pkg-config --cflags  -- no-such-lib]\nPackage no-such-lib was not found in the pkg-config search path.\n"
            {:keys [result err]} (run (str lines no-module) (not-built "m/b") (not-built "m/k"))]
        (is (= [:failed ["m/b.TestB" "m/k.TestK"]] ((juxt :outcome :missing) result)))
        (is (str/includes? err (str "m/b.TestB, m/k.TestK\n  " (str/join "\n  " (str/split-lines lines)) "\nmurmuration: ")))
        (is (str/includes? err "no module of go.mod has the package example.invalid/x"))))))

(deftest the-output-of-a-package-is-not-mixed-with-that-of-another
  (let [says (fn [pkg text] {:Action "output" :Package pkg :Output (str text "\n")})
        {:keys [out]}
        (run-tests {"m/a" ["TestA"] "m/b" ["TestB"]}
                   :answer (fn [_] {:exit 0 :err ""
                                    :out (apply events
                                                (concat ["go says" (says "m/a" "a 1") (says "m/b" "b 1")
                                                         (says "m/a" "a 2") (says "m/b" "b 2")]
                                                        (passed "m/b" "TestB")
                                                        [(says "m/a" "a 3")]
                                                        (passed "m/a" "TestA")))}))]
    (is (= "go says\nb 1\nb 2\na 1\na 2\na 3\n" out) "in the order in which the packages end")))
