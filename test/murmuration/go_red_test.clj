(ns murmuration.go-red-test
  "Modules on which go test is red, with the real analyzer and the real go: a run
  of murmuration has to be red too, or at least not recorded. Without a go
  program each test prints one line and passes, as in
  murmuration.go-toolchain-test."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.go-build :as go-build]
            [murmuration.go-shop :as shop :refer [module! test-file]]
            [murmuration.run :as run])
  (:import (java.net InetAddress ServerSocket)))

(defn- go-run
  "murmuration.run in `root`: {:code :out :err}; an exception is code 2, as in
  -main. `env` is added to the environment."
  [root & {:keys [args env]}]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        code (binding [*out* out *err* err]
               (shell/with-sh-env (merge (:env @shop/go-env) env)
                 (try (run/execute (run/options args) root)
                      (catch Exception e (println (ex-message e)) 2))))]
    {:code code :out (str out) :err (str err)}))

(defn- go-test-is-red? [root & flags]
  (not (zero? (:exit (apply shell/sh (concat ["go" "test" "-count=1"] flags
                                             ["./..." :dir (str root) :env (:env @shop/go-env)]))))))

(defn- recorded? [root] (boolean (baseline/load root)))

(def ^:private passes (test-file "lib" [] "func TestA(t *testing.T) {}"))

(deftest a-cached-result-is-no-run
  (when-let [analyzer (shop/build-analyzer!)]
    (testing "counted outside go, the test runs each time it is selected"
      (let [log (io/file (shop/temp-dir "murmuration-go-count") "runs")
            root (module! analyzer
                          {"lib/lib_test.go"
                           (test-file "lib" ["os"]
                                      "func TestA(t *testing.T) {"
                                      (str "\tf, err := os.OpenFile(" (pr-str (str log))
                                           ", os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)")
                                      "\tif err != nil {\n\t\tt.Fatal(err)\n\t}"
                                      "\tdefer f.Close()"
                                      "\tf.WriteString(\"x\")\n}")})]
        (doseq [n [1 2 3]]
          (is (= 0 (:code (go-run root :args ["--key" (str "n=" n)]))))
          (is (= n (count (slurp log)))))
        (testing "a later -count of the project wins"
          (shop/put-file! root "murmuration.edn" (pr-str {:analyzer [analyzer] :go-flags ["-count=2"]}))
          (is (= 0 (:code (go-run root))))
          (is (= 5 (count (slurp log)))))))
    (testing "a test that starts a program: the program breaks"
      (let [root (module! analyzer
                          {"tool/main.go" "package main\n\nfunc main() {}\n"
                           "cli/cli_test.go"
                           (test-file "cli" ["os/exec"]
                                      "func TestTool(t *testing.T) {"
                                      "\tif out, err := exec.Command(\"go\", \"run\", \"../tool\").CombinedOutput(); err != nil {"
                                      "\t\tt.Fatalf(\"%v %s\", err, out)\n\t}\n}")})]
        (is (= 0 (:code (go-run root))))
        (shop/put-file! root "tool/main.go" "package main\n\nfunc main() { panic(\"broken\") }\n")
        (dotimes [_ 2]
          (is (= 1 (:code (go-run root)))))
        (is (go-test-is-red? root))))))

(defn- answering
  "Call `f` with the port of a service that answers every connection with
  `text`. The service takes a free port itself and holds it until `f` is done."
  [text f]
  (with-open [server (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))]
    (doto (Thread. #(try (while true
                           (with-open [c (.accept server)]
                             (.write (.getOutputStream c) (.getBytes ^String text))))
                         (catch java.io.IOException _ nil)))
      (.setDaemon true)
      (.start))
    (f (.getLocalPort server))))

(deftest a-service-outside-the-repository
  (when-let [analyzer (shop/build-analyzer!)]
    (let [root (module! analyzer
                        {"db/db_test.go"
                         (test-file "db" ["io" "net" "os"]
                                    "func TestSchema(t *testing.T) {"
                                    "\tport := os.Getenv(\"SERVICE_PORT\")"
                                    "\tif port == \"\" {\n\t\tt.Skip(\"no service\")\n\t}"
                                    "\tc, err := net.Dial(\"tcp\", \"127.0.0.1:\"+port)"
                                    "\tif err != nil {\n\t\tt.Fatal(err)\n\t}"
                                    "\tif b, _ := io.ReadAll(c); string(b) != \"v1\" {"
                                    "\t\tt.Fatalf(\"schema %q\", b)\n\t}\n}")})
          code (fn [text & args]
                 (answering text #(:code (go-run root :args args :env {"SERVICE_PORT" (str %)}))))]
      (is (= 0 (:code (go-run root :env {"SERVICE_PORT" ""}))) "the service is away, the test skips")
      (is (= 1 (code "v2")) "the service is back with a wrong answer")
      (is (= 0 (code "v1" "--key" "schema=1")))
      (is (= 1 (code "v2" "--key" "schema=2")) "another key runs the test"))))

(deftest the-package-asked-for-is-tested
  (when-let [analyzer (shop/build-analyzer!)]
    (let [flagged (fn [pkg body]
                    (test-file pkg ["flag"]
                               "var update = flag.Bool(\"update\", false, \"\")\n"
                               (str "func TestA(t *testing.T) {" body "}")))
          broken " t.Fatal(\"lib is broken\") "]
      (doseq [flags [["-update"] ["."] ["-args" "-update"]]]
        (testing (str flags ": the root package passes, m/lib fails")
          (let [root (module! analyzer {"r_test.go" (flagged "m" "") "lib/lib_test.go" (flagged "lib" broken)}
                              {:go-flags flags})]
            (is (= 1 (:code (go-run root))))
            (is (not (recorded? root))))))
      (testing "a green m/lib is green without a test in the root package"
        (let [root (module! analyzer {"lib/lib_test.go" (flagged "lib" "")} {:go-flags ["-update"]})
              r (go-run root)]
          (is (= 0 (:code r)) (:err r))
          (is (recorded? root)))))))

(deftest flags-that-change-the-build
  (when-let [analyzer (shop/build-analyzer!)]
    (when (shop/c-compiler?)
      (let [impl (fn [constraint n] (str "//go:build " constraint "\n\npackage lib\n\nfunc Impl() int { return " n " }\n"))
            root (module! analyzer
                          {"lib/race.go" (impl "race" 1)
                           "lib/plain.go" (impl "!race" 1)
                           "lib/lib_test.go" (test-file "lib" [] "func TestImpl(t *testing.T) {"
                                                        "\tif Impl() != 1 {\n\t\tt.Fatal(\"broken\")\n\t}\n}")}
                          {:go-flags ["-race"]})]
        (testing "-race: an edit in a file that only the race build has"
          (let [r (go-run root)]
            (is (= 0 (:code r)) (:err r)))
          (shop/put-file! root "lib/race.go" (impl "race" 2))
          (dotimes [_ 2] (is (= 1 (:code (go-run root)))))
          (is (go-test-is-red? root "-race")))
        (testing "-race: a failing test that only the race build has"
          (shop/put-file! root "lib/race.go" (impl "race" 1))
          (shop/put-file! root "lib/race_test.go"
                          (str "//go:build race\n\n"
                               (test-file "lib" [] "func TestRace(t *testing.T) { t.Fatal(\"broken\") }")))
          (let [r (go-run root)]
            (is (= 1 (:code r)))
            (is (str/includes? (:out r) "--- FAIL: TestRace"))))))
    (let [files {"lib/lib_test.go" passes
                 "lib/i_test.go" (str "//go:build integration\n\n"
                                      (test-file "lib" [] "func TestI(t *testing.T) { t.Fatal(\"broken\") }"))}]
      (testing "-tags among the go flags is refused"
        (let [root (module! analyzer files {:go-flags ["-tags=integration"]})
              r (go-run root)]
          (is (= 2 (:code r)))
          (is (str/includes? (:out r) "name the build tags in :tags"))
          (is (not (recorded? root)))))
      (testing "tags in GOFLAGS count for the analyzer and for go test, with -race too"
        (doseq [flags (cond-> [[]] (shop/c-compiler?) (conj ["-race"]))]
          (let [root (module! analyzer files {:go-flags flags})
                r (go-run root :env {"GOFLAGS" "-tags=integration"})]
            (is (= 1 (:code r)))
            (is (str/includes? (:out r) "--- FAIL: TestI"))
            (is (not (str/includes? (:err r) "did not run")))))))))

(deftest a-test-main-that-hides-the-result
  (when-let [analyzer (shop/build-analyzer!)]
    (testing "it leaves with 0 after a failed test"
      (let [root (module! analyzer
                          {"a/a_test.go" (test-file "a" ["os"]
                                                    "func TestMain(m *testing.M) {\n\tm.Run()\n\tos.Exit(0)\n}\n"
                                                    "func TestBroken(t *testing.T) { t.Fatal(\"broken\") }")})]
        (dotimes [_ 2]
          (let [r (go-run root)]
            (is (= 1 (:code r)))
            (is (str/includes? (:err r) "m/a.TestBroken"))))
        (is (not (recorded? root)))))
    (testing "it leaves with 0 before the example with an Output comment"
      (let [root (module! analyzer
                          {"b/b_test.go"
                           (str "package b\n\nimport (\n\t\"fmt\"\n\t\"os\"\n\t\"testing\"\n)\n\n"
                                "func TestMain(m *testing.M) { os.Exit(0) }\n\n"
                                "func ExampleB() {\n\tfmt.Println(\"y\")\n\t// Output: x\n}\n")})
            r (go-run root)]
        (is (= 1 (:code r)))
        (is (str/includes? (:err r) "did not run the selected test: m/b.ExampleB"))
        (is (not (recorded? root)))))))

(def ^:private with-a-caller
  {"lib/lib.go" "package lib\n\nfunc Used() int { return 1 }\n"
   "lib/lib_test.go" (test-file "lib" [] "func TestUsed(t *testing.T) { _ = Used() }")
   "cmd/app/main.go" "package main\n\nimport \"m/lib\"\n\nfunc main() { println(lib.Used()) }\n"})

(deftest a-package-without-tests-that-does-not-compile
  (when-let [analyzer (shop/build-analyzer!)]
    (testing "a caller in a package without tests is forgotten"
      (let [root (module! analyzer with-a-caller)
            names #(set (.list (io/file root %)))
            before [(names ".") (names "cmd/app")]]
        (is (= 0 (:code (go-run root))))
        (is (= before [(names ".") (names "cmd/app")]) "the build leaves no binary behind")
        (shop/put-file! root "lib/lib.go" "package lib\n\nfunc Used(n int) int { return n }\n")
        (shop/put-file! root "lib/lib_test.go" (test-file "lib" [] "func TestUsed(t *testing.T) { _ = Used(1) }"))
        (dotimes [_ 2]
          (let [r (go-run root)]
            (is (= 1 (:code r)))
            (is (str/includes? (:err r) "cmd/app/main.go:5:23: not enough arguments") "what go says is shown")
            (is (str/includes? (:err r) "the module does not compile: m/cmd/app"))))
        (is (go-test-is-red? root))))
    (testing "a change that selects no test"
      (let [root (module! analyzer with-a-caller)]
        (is (= 0 (:code (go-run root))))
        (shop/put-file! root "cmd/app/main.go" "package main\n\nfunc main() { x := 1 }\n")
        (let [r (go-run root)]
          (is (= 1 (:code r)))
          (is (str/includes? (:out r) "0 tests to run, 1 skipped")))))
    (testing "the first run"
      (let [root (module! analyzer (assoc with-a-caller "cmd/app/main.go" "package main\n\nfunc main() { x := 1 }\n"))]
        (is (= 1 (:code (go-run root))))
        (is (not (recorded? root)))))
    (testing "a single main package leaves no binary either"
      (let [root (module! analyzer {"main.go" "package main\n\nfunc main() {}\n"
                                    "main_test.go" (test-file "main" [] "func TestA(t *testing.T) {}")})
            before (set (.list root))]
        (is (= 0 (:code (go-run root))))
        (is (= before (set (.list root))))))))

(deftest the-module-is-compiled-and-not-linked
  (when-let [analyzer (shop/build-analyzer!)]
    (doseq [[label files] {"without a test" {}
                           "with a test" {"plug/p_test.go" (test-file "main" [] "func TestP(t *testing.T) { _ = V }")}}]
      (testing (str "a package main without func main, " label)
        (let [root (module! analyzer (merge {"plug/p.go" "package main\n\nvar V = 1\n"
                                             "lib/lib_test.go" passes}
                                            files))
              r (go-run root)]
          (is (not (go-test-is-red? root)))
          (is (= 0 (:code r)) (:err r))
          (is (recorded? root)))))
    (doseq [[label text said]
            [["a type error" "package main\n\nfunc main() { var x int = \"s\"; _ = x }\n" "cmd/main.go:3:27: "]
             ["a missing import" "package main\n\nimport _ \"m/gone\"\n\nfunc main() {}\n" "cmd/main.go:3:8: "]
             ["an embed without a file"
              "package main\n\nimport _ \"embed\"\n\n//go:embed gone.txt\nvar text string\n\nfunc main() { _ = text }\n"
              "pattern gone.txt: no matching files found"]]]
      (testing (str label " in a package without tests")
        (let [root (module! analyzer {"cmd/main.go" text "lib/lib_test.go" passes})
              r (go-run root)]
          (is (= 1 (:code r)))
          (is (str/includes? (:err r) said) (:err r))
          (is (str/includes? (:err r) "murmuration: the module does not compile"))
          (is (not (recorded? root)))
          (is (go-test-is-red? root)))))))

(deftest a-vet-error-in-a-package-without-a-selected-test
  (when-let [analyzer (shop/build-analyzer!)]
    (let [sound {"lib/lib_test.go" passes
                 "app/app.go" "package app\n\nfunc F() {}\n"
                 ;; a second package named lib: their test binaries share a name
                 "x/lib/lib_test.go" passes}
          finding {"printf" "package app\n\nimport \"fmt\"\n\nfunc F() { fmt.Printf(\"%d\\n\", \"x\") }\n"
                   "slog" "package app\n\nimport \"log/slog\"\n\nfunc F() { slog.Info(\"x\", \"key\") }\n"
                   "assign" "package app\n\nfunc F(x int) int {\n\tx = x\n\treturn x\n}\n"}
          with-finding #(assoc sound "app/app.go" (finding %))]
      (testing "a check of go test, after a green run"
        (let [root (module! analyzer sound)]
          (is (= 0 (:code (go-run root))))
          (shop/put-file! root "app/app.go" (finding "printf"))
          (dotimes [_ 2]
            (let [r (go-run root)]
              (is (= 1 (:code r)))
              (is (str/includes? (:err r) "app/app.go:5:"))
              (is (str/includes? (:err r) "the vet checks that go test runs do not pass"))))
          (is (go-test-is-red? root))))
      (testing "one that go help test does not list"
        (let [root (module! analyzer (with-finding "slog"))]
          (is (= (go-test-is-red? root) (= 1 (:code (go-run root)))))))
      (testing "-vet=off, in the go flags or in GOFLAGS"
        (is (= 0 (:code (go-run (module! analyzer (with-finding "printf") {:go-flags ["-vet=off"]})))))
        (is (= 0 (:code (go-run (module! analyzer (with-finding "printf")) :env {"GOFLAGS" "-vet=off"})))))
      (testing "a check that go test does not run"
        (let [root (module! analyzer (with-finding "assign"))
              r (go-run root)]
          (is (not (go-test-is-red? root)))
          (is (= 0 (:code r)) (:err r))
          (is (recorded? root)))
        (is (= 1 (:code (go-run (module! analyzer (with-finding "assign") {:go-flags ["-vet=assign"]}))))
            "unless -vet names it"))
      (testing "a go whose list of checks cannot be read"
        (with-redefs [go-build/vet-checks (constantly nil)]
          (doseq [[files code] [[sound 0] [(with-finding "printf") 1] [(with-finding "assign") 0]]]
            (let [root (module! analyzer files)
                  before (set (.list root))
                  r (go-run root)]
              (is (= code (:code r)) (:err r))
              (is (= before (set (.list root))) "no test binary is left"))))))))

(deftest goflags-does-not-change-what-the-vet-step-does
  (when-let [analyzer (shop/build-analyzer!)]
    (let [app #(hash-map "lib/lib_test.go" passes "app/app.go" (str "package app\n\n" %))
          sound (app "func F() {}\n")
          wrong (app "import \"fmt\"\n\nfunc F() { fmt.Printf(\"%d\\n\", \"x\") }\n")
          run (fn [root goflags & [env]] (go-run root :env (merge {"GOFLAGS" goflags} env)))]
      (testing "a coverage profile keeps what the tests wrote"
        (let [root (module! analyzer (assoc sound
                                            ".gitignore" "cover.out\n"
                                            "lib/lib.go" "package lib\n\nfunc G() int { return 1 }\n"
                                            "lib/lib_test.go" (test-file "lib" [] "func TestG(t *testing.T) { G() }")))]
          (is (= 0 (:code (run root "-coverprofile=cover.out"))))
          (is (str/includes? (slurp (io/file root "cover.out")) "m/lib/lib.go:"))))
      (testing "an empty build cache and -covermode: no check that go test does not run"
        (let [root (module! analyzer (app "func F(x int) int {\n\tx = x\n\treturn x\n}\n") {:go-flags ["-trimpath"]})
              cache (io/file (:dir @shop/go-env) "empty-cache")
              r (with-redefs [run/plan (let [plan run/plan]
                                         (fn [m] (assoc (plan m) :run [] :moved? true)))]
                  (run root "-covermode=atomic" {"GOCACHE" (.getAbsolutePath cache)}))]
          (is (= 0 (:code r)) (:err r))))
      (testing "-vettool, which go test does not read"
        (is (= 1 (:code (run (module! analyzer wrong) "-vettool=/bin/true"))))
        (is (= 0 (:code (run (module! analyzer sound) "-vettool=/bin/false")))))
      (testing "-fix changes no source"
        (let [text "package app\n\nimport \"fmt\"\n\nfunc F(s string) { fmt.Printf(s) }\n"
              root (module! analyzer (assoc sound "app/app.go" text))]
          (is (= 1 (:code (run root "-fix"))))
          (is (= text (slurp (io/file root "app/app.go"))))))
      (testing "-diff"
        (is (= 0 (:code (run (module! analyzer sound) "-diff"))))
        (is (= 1 (:code (run (module! analyzer wrong) "-diff"))))))))

(deftest a-package-that-does-not-load
  (when-let [analyzer (shop/build-analyzer!)]
    (doseq [[label path text named] [["another package name" "only/a.go" "package aaa\n" "only"]
                                     ["a syntax error" "only/a.go" "package only\n\nfunc {\n" "only/a.go:3:"]
                                     ["a broken package clause" "only/a.go" "packge only\n" "only/a.go:1:"]]]
      (testing label
        (let [root (module! analyzer {"only/only_test.go" (test-file "only" [] "func TestOnly(t *testing.T) {}")})]
          (is (= 0 (:code (go-run root))))
          (let [before (baseline/load root)]
            (shop/put-file! root path text)
            (dotimes [_ 2]
              (let [r (go-run root)]
                (is (= 2 (:code r)))
                (is (str/includes? (:out r) named))
                (is (not (str/includes? (:out r) "goroutine")))))
            (is (= before (baseline/load root)))
            (is (go-test-is-red? root))
            (testing "and is repaired"
              (io/delete-file (io/file root path))
              (is (= 0 (:code (go-run root)))))))))
    (testing "a file that git ignores is not in the old revision, and that is no error"
      (let [root (module! analyzer {".gitignore" "gen.txt\n"
                                    "lib/gen.txt" "1"
                                    "lib/lib.go" "package lib\n\nimport _ \"embed\"\n\n//go:embed gen.txt\nvar Gen string\n"
                                    "lib/lib_test.go" passes})]
        (dotimes [_ 2]
          (let [r (go-run root)]
            (is (= 0 (:code r)) (:out r))))))))

(deftest an-ignored-file-deleted-after-a-green-run
  (when-let [analyzer (shop/build-analyzer!)]
    (doseq [[label gone files]
            [["a generated file of a package" "lib/gen.go"
              {"lib/gen.go" "package lib\n\nfunc G() int { return 1 }\n"
               "lib/lib.go" "package lib\n\nfunc F() int { return G() }\n"
               "lib/lib_test.go" (test-file "lib" [] "func TestF(t *testing.T) { _ = F() }")}]
             ["a generated package" "gen/gen.go"
              {"gen/gen.go" "package gen\n\nfunc G() int { return 1 }\n"
               "lib/lib_test.go" (test-file "lib" ["m/gen"] "func TestF(t *testing.T) { _ = gen.G() }")}]
             ["a helper of the tests" "lib/gen_test.go"
              {"lib/gen_test.go" "package lib\n\nfunc helper() int { return 1 }\n"
               "lib/lib_test.go" (test-file "lib" [] "func TestF(t *testing.T) { _ = helper() }")}]
             ["a file that a test reads" "lib/gen.txt"
              {"lib/gen.txt" "1"
               "lib/lib_test.go" (test-file "lib" ["os"] "func TestF(t *testing.T) {"
                                            "\tif _, err := os.ReadFile(\"gen.txt\"); err != nil {\n\t\tt.Fatal(err)\n\t}\n}")}]
             ["a generated file of a package without tests" "cmd/gen.go"
              {"cmd/gen.go" "package main\n\nfunc g() {}\n"
               "cmd/main.go" "package main\n\nfunc main() { g() }\n"
               "lib/lib_test.go" passes}]
             ["an embedded file of a package without tests" "cmd/gen.txt"
              {"cmd/gen.txt" "1"
               "cmd/main.go" "package main\n\nimport _ \"embed\"\n\n//go:embed gen.txt\nvar text string\n\nfunc main() { println(text) }\n"
               "lib/lib_test.go" passes}]]]
      (testing label
        (let [root (module! analyzer (assoc files ".gitignore" "gen*\n"))
              r (go-run root)]
          (is (= 0 (:code r)) (str (:out r) (:err r)))
          (io/delete-file (io/file root gone))
          (dotimes [_ 2]
            (let [r (go-run root)]
              (is (= 1 (:code r)))
              (is (str/includes? (:out r) (str "since the last green run: " gone)))))
          (is (go-test-is-red? root)))))))

(deftest a-branch-switched-during-the-analysis
  (when-let [analyzer (shop/build-analyzer!)]
    (let [dir (shop/temp-dir "murmuration-go-switch")
          mark (io/file dir "switch")
          script (io/file dir "analyzer.sh")
          _ (spit script (str "'" analyzer "' \"$@\"; r=$?\n"
                              "case \"$2\" in */old) ;; *) if [ -f '" mark "' ]; then rm '" mark
                              "'; git -C \"$2\" checkout -q good; fi ;; esac\nexit $r\n"))
          root (module! "sh"
                        {"lib/lib.go" "package lib\n\nfunc F() int { return 1 }\n"
                         "lib/lib_test.go" (test-file "lib" [] "func TestF(t *testing.T) {"
                                                      "\tif F() != 1 {\n\t\tt.Fatal(\"broken\")\n\t}\n}")}
                        {:analyzer ["sh" (str script)]})]
      (shop/git! root "branch" "good")
      (shop/git! root "checkout" "-q" "-b" "work")
      (shop/put-file! root "lib/lib.go" "package lib\n\nfunc F() int { return 2 }\n")
      (shop/git! root "commit" "-qam" "broken")
      (spit mark "")
      (let [r (go-run root)]
        (is (= 0 (:code r)) "the tests passed, on the other branch")
        (is (str/includes? (:err r) "this run is not recorded, files changed while it ran: lib/lib.go"))
        (is (not (recorded? root))))
      (shop/git! root "checkout" "-q" "work")
      (is (= 1 (:code (go-run root)))))))

(deftest more-tests-than-one-pattern-holds
  (when-let [analyzer (shop/build-analyzer!)]
    (let [names (for [i (range 3000)] (format "TestWithALongNameThatSaysWhatItProvesAndWhy_%04d" i))
          root (module! analyzer {"l/l_test.go" (apply test-file "l" [] (for [n names] (str "func " n "(t *testing.T) {}")))})
          r (go-run root)]
      (is (= 0 (:code r)) (:err r))
      (is (= names (sort (map second (re-seq #"(?m)^=== RUN   (\w+)$" (:out r)))))))))
