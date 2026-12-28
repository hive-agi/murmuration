(ns murmuration.outcome-test
  "The outcomes as data, what go says read into causes with the shell stood in,
  and Clojure test namespaces that do not load, loaded for real."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as test :refer [deftest is testing]]
            [cognitect.test-runner :as tr]
            [kaocha.classpath :as kcp]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.clojure-project :as clojure-project]
            [murmuration.adapter.cognitect :as cognitect]
            [murmuration.adapter.go-build :as go-build]
            [murmuration.adapter.go-cause :as go-cause]
            [murmuration.adapter.go-project :as go]
            [murmuration.adapter.selection :as selection]
            [murmuration.go-shop :as shop]
            [murmuration.outcome :as outcome]))

(deftest the-set-is-closed
  (is (= {:green 0 :failed 1 :not-run 2} outcome/exit-codes))
  (is (= #{:program-missing :program-unfit :dependency-missing} (set (keys outcome/categories))))
  (is (= [:green :failed :failed :green :failed :not-run]
         (map outcome/of [true false nil {:ok? true} {:ok? false} {:ok? false :outcome :not-run}]))))

(deftest a-cause-is-at-most-three-lines
  (let [cause {:category :program-missing :missing "go" :todo "install\ngo" :said "no\tgo"}]
    (is (= [] (vec (outcome/lines []))))
    (is (= ["murmuration: not run, a program is missing: go" "  to do: install go" "  no go"]
           (outcome/lines [cause cause])))
    (is (= "murmuration: 1 of 2 tests not run, a program is missing: go (and 1 more)"
           (first (outcome/lines [(assoc cause :what "1 of 2 tests not run") (assoc cause :missing "git")]))))
    (is (= cause (outcome/cause-in (RuntimeException. "outer" (outcome/error cause)))))
    (is (nil? (outcome/cause-in (ex-info "other" {}))))))

(deftest a-program-that-java-cannot-start
  (doseq [text ["Cannot run program \"git\": error=2, No such file or directory"
                "Cannot run program \"git\" (in directory \"/repo\"): Exec failed, error: 2 (No such file or directory) "
                "Cannot run program \"git\": CreateProcess error=2, The system cannot find the file specified"]]
    (is (= "git" (:missing (outcome/missing-program text))) text))
  (is (nil? (outcome/missing-program "Cannot run program \"git\": error=13, Permission denied")))
  (is (nil? (outcome/missing-program "Cannot run program \"git\": error=26, Text file busy"))))

(deftest cgo-is-asked-once-and-only-for-a-flag-that-needs-it
  (let [calls (atom [])
        cause (fn [flags out]
                (reset! calls [])
                (with-redefs [shell/sh (fn [& args] (swap! calls conj args) {:exit 0 :out out :err ""})]
                  (go-build/without-cgo {:root "/repo" :settings {:go-flags flags}})))]
    (is (nil? (cause ["-short" "-race=false"] "0\ncc\nlinux\n")))
    (is (= [] @calls))
    (is (= "go builds without cgo, which -race needs" (:missing (cause ["-race"] "0\ngit\nlinux\n"))))
    (is (= [["go" "env" "CGO_ENABLED" "CC" "GOOS" :dir "/repo"]] @calls))
    (is (= "the C compiler /nowhere/cc, which -msan needs" (:missing (cause ["-msan"] "0\n/nowhere/cc\nlinux\n"))))
    (is (nil? (cause ["-race"] "1\ncc\nlinux\n")))
    (testing "on macOS -race works without cgo, -asan does not"
      (is (nil? (cause ["-race"] "0\ncc\ndarwin\n")))
      (is (some? (cause ["-race" "-asan"] "0\ncc\ndarwin\n"))))
    (is (nil? (with-redefs [shell/sh (fn [& _] (throw (java.io.IOException. "no go")))]
                (go-build/without-cgo {:root "/repo" :settings {:go-flags ["-race"]}}))))))

(deftest what-go-says-is-read-and-the-rest-is-not-guessed
  (let [root (shop/temp-dir "murmuration-cause")
        read-text #(mapv (juxt :category :missing) (go-cause/causes root %))]
    (spit (io/file root "go.mod") "module m\n")
    (doseq [[text category missing]
            [["go: github.com/a/b@v1.2.3: Get \"https://proxy.golang.org/x\": dial tcp: lookup failed"
              :dependency-missing "the module github.com/a/b@v1.2.3"]
             ["a.go:3:8: unrecognized import path \"example.invalid/x\": https fetch: Get \"https://example.invalid/x\""
              :dependency-missing "the module of example.invalid/x"]
             ["a.go:3:8: missing go.sum entry for module providing package a.b/c; to add:\n\tgo get m"
              :dependency-missing "go.sum has no entry for a.b/c"]
             ["go: x@v1.0.0: replacement directory ../x does not exist"
              :dependency-missing "the directory ../x of a replace in go.mod"]
             ["git: exec: \"git\": executable file not found in $PATH"
              :program-missing "git"]]]
      (is (= [[category missing]] (read-text text)) text))
    (testing "nothing is guessed"
      (doseq [text ["" "go: something new happened" "a.go:3:8: package strigns is not in std"
                    "a.go:3:8: no required module provides package m/gone; to add it:"]]
        (is (= [] (read-text text)) text)))
    (testing "an error in the source wins over what is missing"
      (is (= [] (read-text "a.go:3:8: undefined: X\nb.go:3:8: no required module provides package a.b/c; to add it:"))))))

(defn- run-go [answer]
  (with-redefs [shell/sh (fn [& _] answer)]
    (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
      ((:run-tests go/adapter) {:root "/repo" :settings {:go-flags [] :tags []} :plan {}
                                :names [(symbol nil "m/lib.TestA")]}))))

(deftest an-unknown-message-stands-below-the-sentence
  (is (= {:ok? false :outcome :failed :missing ["m/lib.TestA"] :skipped [] :failed []
          :error "murmuration: go test did not run the selected test: m/lib.TestA\n  go: something new"}
         (run-go {:exit 2 :out "" :err "go: something new\n"})))
  (testing "ten lines of it at most"
    (is (str/ends-with? (:error (run-go {:exit 2 :out "" :err (str/join "\n" (range 14))}))
                        "\n  9\n  (4 more above)"))))

(deftest an-analyzer-built-with-an-older-go
  (let [said "murmuration-go: cannot load the package in lib: package requires newer Go version go1.99 (application built with go1.24)"
        e (try (with-redefs [shell/sh (fn [& _] {:exit 1 :out "" :err said})]
                 ((:analyze go/adapter) {:root "/repo" :settings {:analyzer ["/opt/murmuration-go"] :tags []}}))
               (catch Exception e e))]
    (is (= :program-unfit (:category (outcome/cause-in e))))
    (is (str/includes? (ex-message e) "to do: build the analyzer again, "))
    (is (str/includes? (ex-message e) "go build -o /opt/murmuration-go ."))))

(deftest only-a-flag-that-murmuration-gives-tells-the-version
  (let [message (fn [flag]
                  (try (with-redefs [shell/sh (fn [& _] {:exit 2 :out "" :err (str "flag provided but not defined: " flag "\nUsage of a:\n")})]
                         ((:analyze go/adapter) {:root "/repo" :settings {:analyzer ["a" "-fast"] :tags []}}))
                       (catch Exception e (ex-message e))))]
    (is (str/includes? (message "-old") "is of another version of murmuration"))
    (is (str/starts-with? (message "-fast") "murmuration: the Go analyzer failed (exit 2): flag provided but not defined: -fast"))))

(deftest the-runners-name-a-missing-git
  (is (= ["murmuration: all 1 test namespaces, murmuration failed, running everything: a program is missing: git"]
         (with-redefs [shell/sh (fn [& _] (throw (java.io.IOException. "Cannot run program \"git\": error=2, No such file or directory")))]
           (:lines (selection/plan-for {:root "." :candidates '[a-test] :env {} :classpath []}))))))

;; ------------------------------------------------- Clojure namespaces, loaded

(defn- namespaces!
  "A directory on the classpath with test/<name>.clj for each of `files`."
  [files]
  (let [root (shop/temp-dir "murmuration-load")]
    (doseq [[path text] files] (shop/put-file! root (str "test/" path) text))
    (kcp/add-classpath (io/file root "test"))
    root))

(defn- test-ns-text [nm requires & [body]]
  (str "(ns " nm " (:require [clojure.test :refer [deftest is]]" requires "))\n" body "\n"))

(defn- quietly
  "Call `f`, which runs tests, apart from the report of this run: [value text]."
  [f]
  (let [text (java.io.StringWriter.)]
    [(binding [*out* text *err* text test/*test-out* text] (f)) (str text)]))

(deftest a-clojure-dependency-that-is-missing
  (namespaces! {"nr1/fine_test.clj" (test-ns-text "nr1.fine-test" "" "(deftest t (is true))")
                "nr1/red_test.clj" (test-ns-text "nr1.red-test" "" "(deftest t (is false))")
                "nr1/lib_test.clj" (test-ns-text "nr1.lib-test" " [no.such-lib :as l]")
                "nr1/class_test.clj" "(ns nr1.class-test (:import (no.such Thing)))\n"
                "nr1/broken_test.clj" (test-ns-text "nr1.broken-test" "" "(def x undefined-name)")
                "nr1/file_test.clj" (test-ns-text "nr1.file-test" "" "(def x (slurp \"no-such-file\"))")})
  (let [go (fn [& names] (let [[r text] (quietly #((:run-tests clojure-project/adapter) {:names names}))]
                           [(outcome/of r) text]))]
    (testing "a namespace"
      (let [[ended text] (go 'nr1.lib-test)]
        (is (= :not-run ended))
        (is (str/includes? text "murmuration: not run, a dependency of the project is missing: the namespace no.such-lib is not on the classpath\n  to do: "))
        (is (str/includes? text "nr1/lib_test.clj") "the file that asks for it")
        (is (str/includes? text "  Could not locate no/such_lib__init.class"))))
    (testing "a class"
      (let [[ended text] (go 'nr1.class-test)]
        (is (= :not-run ended))
        (is (str/includes? text "the class no.such.Thing is not on the classpath"))))
    (testing "beside a test that passed, and one that failed"
      (let [[ended text] (go 'nr1.fine-test 'nr1.lib-test)]
        (is (= :not-run ended))
        (is (str/includes? text "murmuration: 1 of 2 selected test namespaces not run, a dependency"))
        (is (str/includes? text "Ran 1 tests")))
      (let [[ended text] (go 'nr1.red-test 'nr1.lib-test)]
        (is (= :failed ended))
        (is (str/includes? text "FAIL in ("))
        (is (str/includes? text "1 of 2 selected test namespaces not run"))))
    (testing "a namespace that does not compile, or that reads a file that is gone, is no missing dependency"
      (doseq [[nm said] '{nr1.broken-test "Unable to resolve symbol: undefined-name" nr1.file-test "no-such-file"}]
        (let [[ended text] (go nm)]
          (is (= :failed ended))
          (is (str/includes? text (str "murmuration: " nm " does not load: ")))
          (is (str/includes? text said))
          (is (not (str/includes? text "is missing"))))))
    (is (= :green (first (go 'nr1.fine-test))))))

(deftest the-cognitect-runner-with-a-missing-dependency
  (doseq [[prefix text code said]
          [["nr2" (test-ns-text "nr2.x-test" " [no.such-lib]") 2 "murmuration: not run, a dependency of the project is missing: the namespace no.such-lib"]
           ["nr3" (test-ns-text "nr3.x-test" "" "(def x undefined-name)") 1 "murmuration: the test run raised: "]
           ["nr4" (test-ns-text "nr4.x-test" "" "(clojure.test/use-fixtures :once (fn [_] (require 'no.such-lib)))\n(deftest t (is true))")
            1 "murmuration: the test run raised: "]]]
    (testing prefix
      (let [root (namespaces! {(str prefix "/x_test.clj") text})
            _ (shop/put-file! root "deps.edn" "{:aliases {:test {:extra-paths [\"test\"]}}}")
            _ (shop/git! root "init" "-q")
            _ (shop/git! root "add" "deps.edn" "test")
            _ (shop/git! root "commit" "-q" "-m" "first")
            [ended printed] (quietly #(cognitect/execute [] {} root (fn [_] (tr/test {:dir #{(str (io/file root "test"))}}))))]
        (is (= code ended) printed)
        (is (str/includes? printed said))
        (is (nil? (baseline/load root)))))))
