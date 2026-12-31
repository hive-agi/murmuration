(ns murmuration.outcome-test
  "The outcomes as data, what go says read into causes with the shell stood in,
  and Clojure test namespaces that do not load, loaded for real."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as test :refer [deftest is testing]]
            [cognitect.test-runner :as tr]
            [kaocha.classpath :as kcp]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.classpath :as classpath]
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
             ["go: a.b/c@latest: unable to resolve git version: failed to execute git version: exec: \"git\": executable file not found in $PATH"
              :program-missing "git"]
             ["a.go:3:8: a.b/c@v1.0.0: failed to execute git version: exec: \"git\": executable file not found in $PATH"
              :program-missing "git"]
             ["murmuration-go: err: go command required, not found: exec: \"go\": executable file not found in $PATH: stderr: "
              :program-missing "go"]]]
      (is (= [[category missing]] (read-text text)) text))
    (testing "nothing is guessed"
      (doseq [text ["" "go: something new happened" "a.go:3:8: package strigns is not in std"
                    "a.go:3:8: no required module provides package m/gone; to add it:"]]
        (is (= [] (read-text text)) text)))
    (testing "the words of a message inside an expression of the project are no message"
      (doseq [words ["go: -race requires cgo" "exec: \\\"docker\\\": executable file not found in $PATH"
                     "cgo: C compiler \\\"cc\\\" not found" "go.mod requires go >= 1.99 (running go 1.27)"
                     "go: inconsistent vendoring in /x" "replacement directory ../x does not exist"
                     "missing go.sum entry for module providing package a.b/c"
                     "no required module provides package a.b/c" "module lookup disabled by GOPROXY=off"
                     "a.b/c@v1.0.0: Get " "unrecognized import path \\\"a.b/c\\\": https fetch"
                     "Cannot run program \\\"git\\\": error=2, No such file"]
              around ["cannot use \"%s\" (untyped string constant) as int value in return statement"
                      "\"%s\" (untyped string constant) is not used"]]
        (is (= [] (read-text (str "a.go:3:8: " (format around words)))) words)))
    (testing "what go says of itself has no position in the source, so behind one it is no message"
      (doseq [text ["-race requires cgo; enable cgo by setting CGO_ENABLED=1"
                    "exec: \"docker\": executable file not found in $PATH"
                    "cgo: C compiler \"cc\" not found" "inconsistent vendoring in /x:"
                    "download go1.99.0 for linux/amd64: toolchain not available"]]
        (is (= 1 (count (read-text (str "go: " text)))) text)
        (is (= [] (read-text (str "a.go:3:8: " text))) text)))
    (testing "an error in the source wins over what is missing"
      (is (= [] (read-text "a.go:3:8: undefined: X\nb.go:3:8: no required module provides package a.b/c; to add it:"))))))

(deftest a-module-that-does-not-compile-and-lacks-a-dependency
  (let [root (shop/temp-dir "murmuration-both")
        compile-text (fn [text]
                       (let [err (java.io.StringWriter.)
                             r (with-redefs [shell/sh (fn [& _] {:exit 1 :out "" :err text})]
                                 (binding [*err* err] (go-build/compile-module {:root root :settings {}})))]
                         [(:outcome r) (subs (str err) (count text))]))
        lookup "cmd/main.go:3:8: module lookup disabled by GOPROXY=off\n"
        no-cc "# runtime/cgo\ncgo: C compiler \"/nowhere/cc\" not found: exec: \"/nowhere/cc\": stat /nowhere/cc: no such file or directory\n"]
    (shop/put-file! root "go.mod" "module m\n\nrequire example.invalid/x v1.0.0\n")
    (shop/put-file! root "cmd/main.go" "package main\n\nimport \"example.invalid/x\"\n")
    (doseq [[label broken] {"assembly" "# m/d\nd/d_amd64.s:2: unrecognized instruction \"NOSUCHOP\"\nasm: assembly of d/d_amd64.s failed\n"
                            "C" "# m/d\nf.c: In function 'f':\nf.c:1:9: warning: unused variable 'x'\nf.c:1:22: error: 'undefined_name' undeclared (first use in this function)\n"
                            "generated code" "# m/d\nd/grammar.y:12: cannot use \"s\" (untyped string constant) as int value in variable declaration\n"
                            "Go" "# m/d\nd/d.go:3:13: cannot use \"s\" (untyped string constant) as int value in variable declaration\n"
                            "no file for this system" "package m/use\n\timports m/a: build constraints exclude all Go files in /m/a\n"}
            [missing text] {"the module of example.invalid/x" lookup, "the C compiler /nowhere/cc" no-cc}
            order [str #(str %2 %1)]]
      (testing (str label ", " missing)
        (let [[ended said] (compile-text (str "go: downloading example.invalid/x v1.0.0\n" (order broken text)))]
          (is (= :failed ended))
          (is (str/starts-with? said "murmuration: the module does not compile"))
          (is (str/includes? said missing) "both are said")
          (is (not (str/includes? (first (str/split-lines said)) "runtime/cgo")) "that is no package of the project"))))
    (testing "only what is missing"
      (doseq [text [lookup no-cc (str no-cc lookup)
                    (str "# m/c\nf.c: In function 'f':\nf.c:1:5: warning: unused variable 'x' [-Wunused-variable]\n" lookup)]]
        (is (= :not-run (first (compile-text text))) text)))))

(deftest what-is-missing-is-said-of-the-other-package-or-of-the-module
  (let [said (fn [text]
               (let [err (java.io.StringWriter.)
                     r (with-redefs [shell/sh (fn [& _] {:exit 1 :out "" :err text})]
                         (binding [*err* err] (go-build/compile-module {:root "/repo" :settings {}})))]
                 [(:outcome r) (filter #(str/starts-with? % "murmuration: ") (str/split-lines (str err)))]))
        lacks "a/a.go:3:8: no required module provides package example.invalid/x; to add it:\n\tgo get example.invalid/x\n"
        broken "# m/b\nb/b.go:3:15: declared and not used: x\n"
        cause "a dependency of the project is missing: no module of go.mod has the package example.invalid/x"]
    (is (= [:failed ["murmuration: the module does not compile: m/b"
                     (str "murmuration: another package could not be compiled, " cause)]]
           (said (str lacks broken))))
    (is (= [:not-run [(str "murmuration: the module could not be compiled, " cause)]]
           (said lacks)))
    (is (= [:failed ["murmuration: the module does not compile: m/b"]]
           (said broken)))))

(deftest a-package-of-the-project-is-no-dependency
  (let [top (shop/temp-dir "murmuration-own")
        root (io/file top "one")
        causes (fn [path]
                 (go-cause/causes root (str "a.go:3:8: no required module provides package " path "; to add it:")))
        proxy-off (fn [path]
                    (shop/put-file! root "a.go" (str "package a\n\nimport \"" path "\"\n"))
                    (concat (go-cause/causes root (str "a.go:3:8: cannot find module providing package " path ": module lookup disabled by GOPROXY=off"))
                            (go-cause/causes root "a.go:3:8: module lookup disabled by GOPROXY=off")))]
    (doseq [[path text] {"one/go.mod" (str "module corp.example/one\n\nreplace corp.example/three => ../three\n\n"
                                           "replace (\n\tcorp.example/four v1.0.0 => " (io/file top "four") "\n"
                                           "\tcorp.example/five => other.example/five v1.0.0\n)\n")
                         "go.work" "go 1.24\n\nuse (\n\t./one\n\t./two\n)\n\nreplace corp.example/six => ./six\n"
                         "two/go.mod" "module \"corp.example/two\" // the second\n"}]
      (shop/put-file! top path text))
    (doseq [module ["one" "two" "three" "four" "six"]
            :let [path (str "corp.example/" module "/old")]]
      (is (= [] (causes path)) path)
      (is (= [] (proxy-off path)) path))
    (doseq [path ["corp.example/five/old" "corp.example/seven" "corp.example/twofold"]]
      (is (= 1 (count (causes path))) path)
      (is (= 2 (count (proxy-off path))) path))
    (is (some? (go/outside-build? root {"GOWORK" "off"})) "a replace with an absolute path can be read")))

(deftest the-longest-module-path-owns-a-package
  (let [root (shop/temp-dir "murmuration-longest")
        missing (fn [path] (mapv :missing (go-cause/causes root (str "a.go:3:8: no required module provides package " path "; to add it:"))))]
    (doseq [[path text] {"go.mod" (str "module corp.example/one\n\nrequire (\n\tcorp.example/one/api v1.0.0\n\tcorp.example/one/local v1.0.0\n"
                                       "\tother.example v1.0.0\n)\n\nreplace corp.example/one/local => ./local\n")
                         "go.work" "go 1.24\n\nuse (\n\t.\n\t./two\n)\n"
                         "two/go.mod" "module other.example/two\n\nrequire corp.example/one/deep/er v1.0.0\n"}]
      (shop/put-file! root path text))
    (doseq [path ["corp.example/one/api" "corp.example/one/api/v" "corp.example/one/deep/er/x" "other.example/three"]]
      (is (= [(str "no module of go.mod has the package " path)] (missing path))))
    (doseq [path ["corp.example/one/apis" "corp.example/one/old" "corp.example/one/local/old" "corp.example/one/deep" "other.example/two/old"]]
      (is (= [] (missing path)) path))))

(deftest a-package-that-vendor-lacks
  (let [root (shop/temp-dir "murmuration-vendor")
        todo (fn [path] (:todo (first (go-cause/causes root (str "a.go:3:8: no required module provides package " path "; to add it:")))))]
    (shop/put-file! root "go.mod" "module m\n\nrequire a.b/c v1.0.0\n")
    (is (= "run go get a.b/c/d" (todo "a.b/c/d")))
    (shop/put-file! root "vendor/modules.txt" "# a.b/c v1.0.0\n## explicit\n")
    (is (= "run go mod vendor" (todo "a.b/c/d")))
    (is (= "run go get a.b/other and go mod vendor" (todo "a.b/other")))))

(defn- run-go [answer & [plan]]
  (with-redefs [shell/sh (fn [& _] answer)]
    (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
      ((:run-tests go/adapter) {:root "/repo" :settings {:go-flags [] :tags []} :plan (or plan {})
                                :names [(symbol nil "m/lib.TestA")]}))))

(deftest what-a-test-prints-is-not-what-go-says
  (let [said "go: exec: \"dockerx\": executable file not found in $PATH\n"
        line (fn [event] (str (json/generate-string event) "\n"))
        fail (line {:Action "fail" :Package "m/lib"})]
    (is (= :failed (:outcome (run-go {:exit 1 :err "" :out (str (line {:Action "output" :Package "m/lib" :Output said}) fail)})))
        "a TestMain that starts a program that is not there")
    (is (= :not-run (:outcome (run-go {:exit 1 :err "" :out (str (line {:Action "build-output" :ImportPath "m/lib" :Output said}) fail)}))))))

(deftest an-example-that-is-only-compiled-is-no-test-that-did-not-run
  (let [r (run-go {:exit 1 :out "" :err "go: a.b/c@v1.0.0: module lookup disabled by GOPROXY=off\n"}
                  {:run [{:ns (symbol nil "m/lib.TestA") :only-compiled? true}]})]
    (is (= [:not-run []] ((juxt :outcome :missing) r)))
    (is (str/starts-with? (:error r) "murmuration: an example could not be compiled, a dependency of the project is missing: "))))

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
  "A directory on the classpath with test/<name>.clj for each of `files`. What an
  earlier run in this JVM loaded, or tried to, is forgotten."
  [files]
  (let [root (shop/temp-dir "murmuration-load")]
    (doseq [[path text] files
            :let [lib (symbol (classpath/path->ns path))]]
      (shop/put-file! root (str "test/" path) text)
      (remove-ns lib)
      (dosync (alter @#'clojure.core/*loaded-libs* disj lib)))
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

(defn- load-and-run
  "The outcome and the text of the Clojure adapter for the test namespaces
  `names`; `root` holds them below test/."
  [root & names]
  (let [[r text] (quietly #((:run-tests clojure-project/adapter)
                            {:root root :settings {:paths ["src"] :test-paths ["test"]} :names names}))]
    [(outcome/of r) text]))

(defn- times-in [text part] (count (re-seq (re-pattern (java.util.regex.Pattern/quote part)) text)))

(deftest a-shared-namespace-that-does-not-load
  (testing "both are selected: the error names its file and line, once"
    (let [root (namespaces! {"ns1/k_test.clj" (test-ns-text "ns1.k-test" " [ns1.shared-test]" "(deftest t (is true))")
                             "ns1/shared_test.clj" (test-ns-text "ns1.shared-test" "" "(def x undefined-name)")})
          [ended text] (load-and-run root 'ns1.k-test 'ns1.shared-test)]
      (is (= :failed ended))
      (is (= 1 (times-in text "Unable to resolve symbol: undefined-name")) text)
      (is (str/includes? text "murmuration: ns1.k-test does not load: "))
      (is (str/includes? text "ns1/shared_test.clj:2"))
      (is (str/includes? text "(1 more test namespace with the same error)"))
      (is (not (str/includes? text "No namespace")))))
  (testing "many tests need it: the real error, the others counted"
    (let [names (for [i (range 12)] (str "t" i "-test"))
          root (namespaces! (into {"ns2/core.clj" "(ns ns2.core)\n(def x undefined-name)\n"}
                                  (for [n names] [(str "ns2/" (str/replace n "-" "_") ".clj")
                                                  (test-ns-text (str "ns2." n) " [ns2.core :as c]")])))
          [ended text] (apply load-and-run root (map #(symbol (str "ns2." %)) names))]
      (is (= :failed ended))
      (is (= 1 (times-in text "does not load")))
      (is (str/includes? text "undefined-name"))
      (is (str/includes? text "(11 more test namespaces with the same error)"))
      (is (not (str/includes? text "not found")))))
  (testing "a class that is missing in its body is one missing dependency for all"
    (let [root (namespaces! {"ns3/core.clj" "(ns ns3.core)\n(def x (no.such.Thing.))\n"
                             "ns3/a_test.clj" (test-ns-text "ns3.a-test" " [ns3.core :as c]")
                             "ns3/b_test.clj" (test-ns-text "ns3.b-test" " [ns3.core :as c]")})
          [ended text] (load-and-run root 'ns3.a-test 'ns3.b-test)]
      (is (= :not-run ended))
      (is (str/starts-with? text "murmuration: not run, a dependency of the project is missing: the class no.such.Thing is not on the classpath\n"))
      (is (str/includes? text "or correct the name in ns3/core.clj:2"))
      (is (= 3 (count (str/split-lines text)))))))

(deftest a-shared-namespace-in-every-form-of-require
  (doseq [[form requires uses] [["refer" " [%s :refer [f]]" "(deftest t (is (= 1 (f))))"]
                                ["plain" " [%s]" "(deftest t (is (= 1 (%s/f))))"]
                                ["da-sh" " [%s]" "(import '(%m Thing))"]]
          [kind body ended-as said] [["lib" "(def driver (no.such.Driver.))" :not-run "the class no.such.Driver is not on the classpath\n"]
                                     ["bad" "(def x undefined-name)" :failed "Unable to resolve symbol: undefined-name"]]]
    (testing (str form " " kind)
      (let [prefix (str "ns8" kind "." form)
            core (str prefix ".core")
            path (fn [n] (str (str/replace (munge n) "." "/") ".clj"))
            fill (fn [s] (-> s (str/replace "%s" core) (str/replace "%m" (munge core))))
            names (for [n ["a" "b" "c"]] (str prefix "." n "-test"))
            root (namespaces! (into {(path core) (str "(ns " core ")\n" body "\n(defn f [] 1)\n(defrecord Thing [])\n")}
                                    (for [n names] [(path n) (test-ns-text n (fill requires) (fill uses))])))
            [ended text] (apply load-and-run root (map symbol names))]
        (is (= ended-as ended) text)
        (is (= 1 (times-in text said)) text)
        (is (not (str/includes? text " more)")) "no namespace of the project is counted as missing")
        (is (= (if (= :failed ended-as) 1 0) (times-in text "(2 more test namespaces with the same error)")) text)
        (is (not (str/includes? text "No namespace")))))))

(deftest what-did-not-load-is-said-before-the-tests-run
  (let [root (namespaces! {"ns4/red_test.clj" (test-ns-text "ns4.red-test" "" "(deftest t (is false))")
                           "ns4/lib_test.clj" (test-ns-text "ns4.lib-test" " [no.such-lib]")
                           "ns4/bad_test.clj" (test-ns-text "ns4.bad-test" "" "(def x undefined-name)")
                           "ns4/fix_test.clj" (test-ns-text "ns4.fix-test" "" "(clojure.test/use-fixtures :once (fn [_] (throw (ex-info \"the fixture broke\" {}))))\n(deftest t (is true))")})
        missing "murmuration: 1 of 3 selected test namespaces not run, a dependency of the project is missing: the namespace no.such-lib"]
    (testing "a failed test, a missing library and a fixture that throws: 1, and all three are said"
      (let [[ended text] (load-and-run root 'ns4.red-test 'ns4.lib-test 'ns4.fix-test)]
        (is (= :failed ended))
        (is (str/includes? text missing))
        (is (str/includes? text "FAIL in ("))
        (is (str/includes? text "murmuration: the test run raised: the fixture broke"))
        (is (< (str/index-of text missing) (str/index-of text "Testing ns4")))))
    (testing "one that does not compile beside a missing library, no test left to run"
      (let [[ended text] (load-and-run root 'ns4.lib-test 'ns4.bad-test)]
        (is (= :failed ended))
        (is (str/includes? text "murmuration: ns4.bad-test does not load: "))
        (is (str/includes? text "murmuration: 1 of 2 selected test namespaces not run, "))))))

(deftest an-error-that-a-test-namespace-caught
  (let [guard (fn [lib] (str "(def ok? (try (require '" lib ") true (catch Throwable _ false)))"))
        passes "\n(deftest t (is true))"
        no-url "\n(def url (throw (ex-info \"DB_URL is not set\" {})))\n"]
    (testing "the one that needs the lib was only named by :as-alias: it did not load"
      (let [root (namespaces! {"rd/cfg.clj" (str "(ns rd.cfg)" no-url)
                               "rd/a_test.clj" (test-ns-text "rd.a-test" " [rd.b-test :as-alias b]" (str (guard "rd.cfg") passes))
                               "rd/b_test.clj" (test-ns-text "rd.b-test" " [rd.cfg :as cfg]" "(deftest t (is false))")})
            [ended text] (load-and-run root 'rd.a-test 'rd.b-test)]
        (is (= :failed ended))
        (is (str/includes? text "murmuration: rd.b-test does not load: "))
        (is (str/includes? text "namespace 'rd.cfg' not found"))
        (is (not (str/includes? text "Testing rd.b-test")))))
    (testing "the namespace is named, and the ones behind it run"
      (let [root (namespaces! {"qd/cfg.clj" (str "(ns qd.cfg)" no-url)
                               "qd/a_test.clj" (test-ns-text "qd.a-test" "" (str (guard "qd.cfg") passes))
                               "qd/b_test.clj" (test-ns-text "qd.b-test" " [qd.cfg :as cfg]" "(deftest t (is false))")
                               "qd/c_test.clj" (test-ns-text "qd.c-test" "" "(deftest t (is false))")})
            [ended text] (load-and-run root 'qd.a-test 'qd.b-test 'qd.c-test)]
        (is (= :failed ended))
        (is (str/includes? text "murmuration: qd.b-test does not load: "))
        (is (str/includes? text "FAIL in ("))
        (is (str/includes? text "Testing qd.c-test"))
        (is (not (str/includes? text "the test run raised")))))
    (testing "a later error of the one that caught it is not the error of the lib"
      (let [root (namespaces! {"pi/x.clj" "(ns pi.x)\n(def x undefined-name)\n"
                               "pi/a_test.clj" (test-ns-text "pi.a-test" "" (str (guard "pi.x") "\n(require 'no.such-lib)" passes))
                               "pi/b_test.clj" (test-ns-text "pi.b-test" " [pi.x :as x]" passes)})
            [ended text] (load-and-run root 'pi.a-test 'pi.b-test)]
        (is (= :failed ended))
        (is (str/includes? text "murmuration: pi.b-test does not load: "))
        (is (str/includes? text "namespace 'pi.x' not found"))
        (is (str/includes? text "murmuration: 1 of 2 selected test namespaces not run, a dependency of the project is missing: the namespace no.such-lib"))))))

(defn- half-loaded!
  "A project with the test namespaces <prefix>.a-test, which names <prefix>.b-test
  with :as-alias and catches its error, and <prefix>.b-test, whose load ends with
  `broken` after its first test."
  [prefix broken]
  (namespaces! {(str prefix "/a_test.clj")
                (test-ns-text (str prefix ".a-test") (str " [" prefix ".b-test :as-alias b]")
                              (str "(def ok? (try (require '" prefix ".b-test) true (catch Throwable _ false)))\n(deftest t (is true))"))
                (str prefix "/b_test.clj")
                (test-ns-text (str prefix ".b-test") "" (str "(deftest t (is true))\n" broken "\n(deftest u (is false))"))}))

(deftest a-test-namespace-that-loaded-only-in-part
  (doseq [[prefix broken ended-as code said] [["hl1" "(def x undefined-name)" :failed 1 "murmuration: hl1.b-test does not load: "]
                                              ["hl2" "(require 'no.such-lib)" :not-run 2 "the namespace no.such-lib is not on the classpath"]]]
    (testing (str "murmuration.run, " broken)
      (let [root (half-loaded! prefix broken)
            names (map #(symbol (str prefix "." %)) ["a-test" "b-test"])
            [ended text] (apply load-and-run root names)]
        (is (= ended-as ended) text)
        (is (str/includes? text said) text)
        (is (str/includes? text (str "Testing " prefix ".a-test")))
        (is (not (str/includes? text (str "Testing " prefix ".b-test"))))))
    (testing (str "cognitect, " broken)
      (let [prefix (str prefix "c")
            said (str/replace said "hl1" "hl1c")
            root (half-loaded! prefix broken)
            _ (shop/put-file! root "deps.edn" "{:aliases {:test {:extra-paths [\"test\"]}}}")
            _ (shop/git! root "init" "-q")
            _ (shop/git! root "add" "deps.edn" "test")
            _ (shop/git! root "commit" "-q" "-m" "first")
            run #(quietly (fn [] (cognitect/execute [] {} root (fn [_] (tr/test {:dir #{(str (io/file root "test"))}})))))
            [ended text] (run)]
        (is (= code ended) text)
        (is (str/includes? text said) text)
        (is (nil? (baseline/load root)))))))

(deftest a-test-namespace-that-another-one-loads-by-its-file
  (doseq [[prefix broken ended-as] [["hl7" "(def x undefined-name)" :failed]
                                    ["hl8" "(require 'no.such-lib)" :not-run]
                                    ["hl9" "" :green]]]
    (testing broken
      (let [root (namespaces! {(str prefix "/a_test.clj")
                               (test-ns-text (str prefix ".a-test") ""
                                             "(try (load \"b_test\") (catch Throwable _ nil))\n(deftest t (is true))")
                               (str prefix "/b_test.clj")
                               (test-ns-text (str prefix ".b-test") "" (str "(deftest t (is true))\n" broken "\n(deftest u (is true))"))})
            [ended text] (apply load-and-run root (map #(symbol (str prefix "." %)) ["a-test" "b-test"]))]
        (is (= ended-as ended) text)))))

(deftest a-load-that-failed-once-and-then-came-to-its-end
  (let [root (namespaces! {"hl3/a_test.clj" (test-ns-text "hl3.a-test" " [hl3.b-test :as-alias b]"
                                                          (str "(try (require 'hl3.b-test) (catch Throwable _ nil))\n"
                                                               "(System/setProperty \"hl3.ready\" \"yes\")\n"
                                                               "(require 'hl3.b-test :reload)\n(deftest t (is true))"))
                           "hl3/b_test.clj" (test-ns-text "hl3.b-test" "" "(when-not (System/getProperty \"hl3.ready\") (throw (ex-info \"not yet\" {})))\n(deftest t (is true))")})]
    (System/clearProperty "hl3.ready")
    (let [[ended text] (load-and-run root 'hl3.a-test 'hl3.b-test)]
      (is (= :green ended) text)
      (is (str/includes? text "Ran 2 tests")))))

(deftest a-half-loaded-namespace-that-wants-a-lib-that-failed-before
  (let [root (namespaces! {"hl5/db.clj" "(ns hl5.db)\n(def driver (no.such.Driver.))\n"
                           "hl5/a_test.clj" (test-ns-text "hl5.a-test" " [hl5.db :as db]" "(deftest t (is true))")
                           "hl5/b_test.clj" (test-ns-text "hl5.b-test" " [hl5.c-test :as-alias c]"
                                                          "(def ok? (try (require 'hl5.c-test) true (catch Throwable _ false)))\n(deftest t (is true))")
                           "hl5/c_test.clj" (test-ns-text "hl5.c-test" "" "(deftest t (is true))\n(require '[hl5.db :as db])")})
        [ended text] (load-and-run root 'hl5.a-test 'hl5.b-test 'hl5.c-test)]
    (is (= :not-run ended) text)
    (is (str/includes? text "2 of 3 selected test namespaces not run, a dependency of the project is missing: the class no.such.Driver is not on the classpath\n") text)
    (is (str/includes? text "Ran 1 tests"))))

(deftest a-namespace-below-the-one-that-did-not-load
  (let [root (namespaces! {"hl4/db.clj" "(ns hl4.db)\n(def driver (no.such.Driver.))\n(defrecord Pool [])\n"
                           "hl4/db/pool.clj" "(ns hl4.db.pool)\n(defn f [] 1)\n(defrecord Conn [])\n"
                           "hl4/a_test.clj" (test-ns-text "hl4.a-test" " [hl4.db :as db]" "(deftest t (is true))")
                           "hl4/b_test.clj" (test-ns-text "hl4.b-test" "" "(deftest t (is (= 1 (hl4.db.pool/f))))")
                           "hl4/c_test.clj" (test-ns-text "hl4.c-test" "" "(import '(hl4.db.pool Conn))\n(deftest t (is true))")})]
    (doseq [[nm said] '{hl4.b-test "ClassNotFoundException: hl4.db.pool" hl4.c-test "ClassNotFoundException: hl4.db.pool.Conn"}]
      (testing nm
        (run! remove-ns ['hl4.a-test 'hl4.db])
        (dosync (alter @#'clojure.core/*loaded-libs* disj 'hl4.a-test 'hl4.db))
        (let [[ended text] (load-and-run root 'hl4.a-test nm)]
          (is (= :failed ended) text)
          (is (str/includes? text (str "murmuration: " nm " does not load: ")) text)
          (is (str/includes? text said) text)
          (is (str/includes? text "1 of 2 selected test namespaces not run, a dependency of the project is missing: the class no.such.Driver") text))))))

(deftest a-lib-whose-body-loads-the-one-that-fails
  (let [root (namespaces! {"ns7/deep.clj" "(ns ns7.deep)\n(def x (no.such.Thing.))\n"
                           "ns7/core.clj" "(ns ns7.core)\n(require 'ns7.deep)\n"
                           "ns7/a_test.clj" (test-ns-text "ns7.a-test" " [ns7.core :as c]")
                           "ns7/b_test.clj" (test-ns-text "ns7.b-test" " [ns7.core :as c]")})
        [ended text] (load-and-run root 'ns7.a-test 'ns7.b-test)]
    (is (= :not-run ended))
    (is (= 3 (count (str/split-lines text))) text)))

(deftest a-namespace-of-the-project-is-no-dependency
  (let [root (namespaces! {"ns5/a_test.clj" (test-ns-text "ns5.a-test" " [ns5.renamed :as r]")
                           "ns5/b_test.clj" (test-ns-text "ns5.b-test" " [com.ns5app.renamed :as r]")
                           "ns5/c_test.clj" (test-ns-text "ns5.c-test" " [com.ns5other.lib :as l]")
                           "ns5/d_test.clj" (test-ns-text "ns5.d-test" "" "(defn f [] conf.port)")})]
    (shop/put-file! root "src/com/ns5app/core.clj" "(ns com.ns5app.core)\n")
    (doseq [[nm said] '{ns5.a-test "ns5/renamed" ns5.b-test "com/ns5app/renamed"}]
      (let [[ended text] (load-and-run root nm)]
        (is (= :failed ended) nm)
        (is (str/includes? text (str "murmuration: " nm " does not load: ")))
        (is (str/includes? text (str "Could not locate " said)))))
    (is (= :not-run (first (load-and-run root 'ns5.c-test))) "com alone says nothing")
    (let [[ended text] (load-and-run root 'ns5.d-test)]
      (is (= :not-run ended))
      (is (str/includes? text "or correct the name in ns5/d_test.clj:2")))))

(deftest a-class-name-of-the-project-is-no-dependency
  (let [root (namespaces! {"ns9/core.clj" "(ns ns9.core)\n(defrecord Purchase [x])\n(defn f [] 1)\n"
                           "ns9/user.clj" "(ns ns9.user)\n(defn g [] (ns9.util/f))\n"
                           "ns9/bad.clj" "(ns ns9.bad)\n(def url undefined-name)\n"
                           "n_9/core.clj" "(ns n-9.core)\n(deftype Purchase [x])\n"
                           "ns9/a_test.clj" (test-ns-text "ns9.a-test" "" "(deftest t (is (= 1 (ns9.other/f))))")
                           "ns9/b_test.clj" (test-ns-text "ns9.b-test" " [ns9.user :as u]")
                           "ns9/c_test.clj" (test-ns-text "ns9.c-test" " [ns9.core]" "(import '(ns9.core Order))")
                           "ns9/d_test.clj" (test-ns-text "ns9.d-test" "" "(try (require 'ns9.bad) (catch Throwable _expected nil))\n(deftest t (is true))")
                           "ns9/e_test.clj" (test-ns-text "ns9.e-test" " [ns9.bad]" "(deftest t (is (= 1 ns9.bad/url)))")
                           "n_9/a_test.clj" (test-ns-text "n-9.a-test" " [n-9.core]" "(import '(n_9.core Order))")
                           "ns9/z_test.clj" (test-ns-text "ns9.z-test" "" "(defn f [] java.util.Dat)")})]
    (doseq [[nm said] '{ns9.a-test "ClassNotFoundException: ns9.other" ns9.b-test "ClassNotFoundException: ns9.util"
                        ns9.c-test "ClassNotFoundException: ns9.core.Order" n-9.a-test "ClassNotFoundException: n_9.core.Order"}]
      (let [[ended text] (load-and-run root nm)]
        (is (= :failed ended) nm)
        (is (str/includes? text (str "murmuration: " nm " does not load: ")))
        (is (str/includes? text said) text)
        (is (not (str/includes? text "is missing")))))
    (testing "one that a test needs and another test caught"
      (let [[ended text] (load-and-run root 'ns9.d-test 'ns9.e-test)]
        (is (= :failed ended))
        (is (str/includes? text "murmuration: ns9.e-test does not load: "))))
    (is (= :not-run (first (load-and-run root 'ns9.z-test))) "a class of Java, misspelt")))

(defn- half-a-library!
  "Compile the class <package>.Uses into test/ of `root` and leave out its
  superclass <package>.Dep, as when a jar behind a jar is not there."
  [root package]
  (let [sources (shop/temp-dir "murmuration-javac")
        out (io/file root "test")
        java-file (fn [nm text]
                    (shop/put-file! sources (str nm ".java") (str "package " package "; public class " text))
                    (str (io/file sources (str nm ".java"))))]
    (.run (javax.tools.ToolProvider/getSystemJavaCompiler) nil nil nil
          (into-array String ["-d" (str out)
                              (java-file "Dep" "Dep { }")
                              (java-file "Uses" "Uses extends Dep { public static int m() { return 2; } }")]))
    (io/delete-file (io/file out (str/replace package "." "/") "Dep.class"))))

(deftest a-class-whose-superclass-is-missing
  (let [uses (fn [nm package] (test-ns-text nm "" (str "(import '(" package " Uses))\n(deftest t (is (= 2 (Uses/m))))")))
        root (namespaces! {"ns10/a_test.clj" (uses "ns10.a-test" "nolib10")
                           "ns10/b_test.clj" (uses "ns10.b-test" "ns10.model")
                           "ns10/c_test.clj" (test-ns-text "ns10.c-test" "" "(throw (NoClassDefFoundError. \"Could not initialize class nolib10.Uses\"))")})]
    (run! #(half-a-library! root %) ["nolib10" "ns10.model"])
    (testing "of a library"
      (let [[ended text] (load-and-run root 'ns10.a-test)]
        (is (= :not-run ended))
        (is (str/includes? text "a dependency of the project is missing: the class nolib10.Dep is not on the classpath\n") text)
        (is (str/includes? text "ns10/a_test.clj:2"))
        (is (str/includes? text "NoClassDefFoundError: nolib10/Dep"))))
    (testing "of the project"
      (is (= :failed (first (load-and-run root 'ns10.b-test)))))
    (testing "a class that is there and whose own start failed"
      (is (= :failed (first (load-and-run root 'ns10.c-test)))))))

(deftest a-macro-that-throws-its-own-exception
  (let [root (namespaces! {"ns6/m_test.clj" (test-ns-text "ns6.m-test" "" "(defmacro m [] (throw (ex-info \"macro m: bad table\" {} (ClassNotFoundException. \"orders\"))))\n(m)")})
        [ended text] (load-and-run root 'ns6.m-test)]
    (is (= :failed ended))
    (is (str/includes? text "macro m: bad table"))
    (is (not (str/includes? text "is missing")))))

(deftest the-cognitect-runner-with-a-missing-dependency
  (doseq [[prefix text code said]
          [["nr2" (test-ns-text "nr2.x-test" " [no.such-lib]") 2 "murmuration: not run, a dependency of the project is missing: the namespace no.such-lib"]
           ["nr3" (test-ns-text "nr3.x-test" "" "(def x undefined-name)") 1 "murmuration: the test run raised: "]
           ["nr4" (test-ns-text "nr4.x-test" "" "(clojure.test/use-fixtures :once (fn [_] (require 'no.such-lib)))\n(deftest t (is true))")
            1 "murmuration: the test run raised: "]
           ["nr5" (test-ns-text "nr5.x-test" " [nr5.renamed]") 1 "Could not locate nr5/renamed"]]]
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
