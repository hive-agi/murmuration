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
