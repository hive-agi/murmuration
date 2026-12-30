(ns murmuration.go-not-run-test
  "Runs that cannot start or finish because something is missing or does not fit,
  with the real go and the real analyzer: exit code 2, the category, nothing
  recorded. A project that does not compile stays red. Without a go program the
  tests print one line and pass; the two that run murmuration in a JVM of its
  own, with a PATH that lacks a program, need none."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.go-shop :as shop :refer [module! test-file]]
            [murmuration.run :as run])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- go-run
  "murmuration.run in `root` with `env` added to the environment."
  [root & [env]]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        code (binding [*out* out *err* err]
               (shell/with-sh-env (merge (:env @shop/go-env) env)
                 (run/exit-code [] root)))]
    {:code code :out (str out) :err (str err)}))

(defn- own-words
  "What murmuration says in `err`, from its first line on."
  [err]
  (vec (drop-while #(not (str/starts-with? % "murmuration:")) (str/split-lines err))))

(defn- not-run
  "Check that `r`, a run in `root`, is not run for the reason `reason`, says what
  to do and quotes the line of the tool that holds `said`, and is not recorded."
  [root r reason todo said]
  (let [[sentence to-do quoted & more] (own-words (:err r))]
    (is (= 2 (:code r)) (str (:out r) (:err r)))
    (is (str/includes? (str sentence) reason))
    (is (str/includes? (str to-do) todo))
    (is (str/includes? (str quoted) said))
    (is (nil? more) "three lines at most")
    (is (nil? (baseline/load root)))))

(defn- program
  "The real path of a program on the PATH of this JVM, or nil."
  [nm]
  (some #(let [f (io/file % nm)] (when (.canExecute f) (.toRealPath (.toPath f) (make-array java.nio.file.LinkOption 0))))
        (str/split (System/getenv "PATH") (re-pattern File/pathSeparator))))

(defn- path-with
  "A directory that holds only the programs `names`, those of them that exist."
  [& names]
  (let [dir (shop/temp-dir "murmuration-path")]
    (doseq [nm names :let [target (program nm)] :when target]
      (Files/createSymbolicLink (.toPath (io/file dir nm)) target (make-array FileAttribute 0)))
    (str dir)))

(def ^:private passes (test-file "lib" [] "func TestA(t *testing.T) {}"))

(defn- in-a-jvm
  "murmuration.run as a program of its own in `root` with the PATH `path`."
  [root path]
  (let [classpath (str/join File/pathSeparator
                            (map #(.getAbsolutePath (io/file %))
                                 (str/split (System/getProperty "java.class.path") (re-pattern File/pathSeparator))))
        {:keys [exit out err]}
        (shell/sh (str (io/file (System/getProperty "java.home") "bin" "java")) "-Xmx512m" "-cp" classpath
                  "clojure.main" "-m" "murmuration.run"
                  :dir (str root) :env (assoc (into {} (System/getenv)) "PATH" path))]
    {:code exit :out out :err err}))

(deftest a-program-that-is-not-on-the-path
  (let [root (module! "murmuration-go" {"lib/lib_test.go" passes})]
    (testing "git"
      (not-run root (in-a-jvm root (path-with "go" "tar"))
               "not run, a program is missing: git" "install git and put it on the PATH" "Cannot run program \"git\""))
    (testing "go"
      (not-run root (in-a-jvm root (path-with "git" "tar"))
               "not run, a program is missing: go" "install go and put it on the PATH" "Cannot run program \"go\""))))

(deftest a-program-is-missing
  (when-let [analyzer (shop/build-analyzer!)]
    (testing "the analyzer"
      (let [root (module! "/nowhere/murmuration-go" {"lib/lib_test.go" passes})]
        (not-run root (go-run root)
                 "a program is missing: the Go analyzer /nowhere/murmuration-go"
                 "cd adapters/go && go build -o /nowhere/murmuration-go ." "Cannot run program")))
    (testing "go, for the analyzer"
      (let [root (module! analyzer {"lib/lib_test.go" passes})]
        (not-run root (go-run root {"PATH" "/nowhere"})
                 "a program is missing: go" "install go" "executable file not found in")))
    (testing "the C compiler that -race needs, before the first test"
      (let [root (module! analyzer {"lib/lib_test.go" passes} {:go-flags ["-race"]})
            r (go-run root {"PATH" (path-with "go" "git")})]
        (not-run root r "a program is missing: the C compiler " "install a C compiler" "CGO_ENABLED=0")
        (is (str/includes? (:err r) "which -race needs"))
        (is (not (str/includes? (:err r) "did not run the selected test")))))
    (testing "the same, with -race only in GOFLAGS: go says it"
      (let [root (module! analyzer {"lib/lib_test.go" passes})]
        (not-run root (go-run root {"PATH" (path-with "go" "git") "GOFLAGS" "-race"})
                 "a program is missing: the C compiler " "install a C compiler" "-race requires cgo")))
    (testing "the C compiler that cgo needs"
      (let [root (module! analyzer {"lib/lib.go" "package lib\n\n// int f() { return 1; }\nimport \"C\"\n\nfunc F() int { return int(C.f()) }\n"
                                    "lib/lib_test.go" (test-file "lib" [] "func TestF(t *testing.T) { F() }")})]
        (not-run root (go-run root {"CGO_ENABLED" "1" "CC" "/nowhere/cc"})
                 "a program is missing: the C compiler /nowhere/cc, which cgo needs" "install a C compiler" "C compiler \"/nowhere/cc\" not found")))))

(defn- analyzer-without-old!
  "The analyzer of this checkout built without the flag -old, as 0.1.0 was."
  []
  (let [dir (shop/temp-dir "murmuration-go-old")
        exe (str (io/file dir "murmuration-go"))]
    (doseq [f (.listFiles (io/file "adapters/go"))
            :when (and (.isFile f) (not (str/ends-with? (.getName f) "_test.go")))]
      (io/copy f (io/file dir (.getName f))))
    (let [main (io/file dir "main.go")
          text (slurp main)
          _ (assert (str/includes? text "flag.Bool(\"old\""))
          _ (spit main (str/replace text "flag.Bool(\"old\"" "flag.Bool(\"other\""))
          {:keys [exit err]} (shell/sh "go" "build" "-o" exe "." :dir (str dir) :env (:env @shop/go-env))]
      (assert (zero? exit) err))
    exe))

(deftest a-program-does-not-fit
  (when-let [analyzer (shop/build-analyzer!)]
    (testing "an analyzer that does not know -old"
      (let [old (analyzer-without-old!)
            root (module! old {"lib/lib_test.go" passes})]
        (not-run root (go-run root)
                 (str "a program does not fit: the Go analyzer " old " is of another version of murmuration")
                 "build the analyzer again, in a checkout of the murmuration you use: cd adapters/go && go build -o "
                 "flag provided but not defined: -old")))
    (testing "a go older than go.mod asks for"
      (let [root (module! analyzer {"go.mod" "module m\n\ngo 1.99\n" "lib/lib_test.go" passes})]
        (not-run root (go-run root {"GOTOOLCHAIN" "local"})
                 "a program does not fit: go is older than the go 1.99 that go.mod asks for"
                 "install go 1.99 or later" "go: go.mod requires go >= 1.99")
        (testing "and that go may fetch and cannot"
          (not-run root (go-run root {"GOTOOLCHAIN" "auto" "GOPROXY" "off"})
                   "a program does not fit: go is older than the go 1.99" "install go 1.99" "toolchain not available"))))
    (testing "cgo switched off, with a compiler there"
      (let [root (module! analyzer {"lib/lib_test.go" passes} {:go-flags ["-race"]})]
        (not-run root (go-run root {"CGO_ENABLED" "0" "CC" "git"})
                 "a program does not fit: go builds without cgo, which -race needs" "CGO_ENABLED=1" "CGO_ENABLED=0")))))

(def ^:private needs-x
  "A module that requires a module nobody can fetch, with its line in go.sum."
  (let [hash "h1:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="]
    {"go.mod" "module m\n\ngo 1.24\n\nrequire example.invalid/x v1.0.0\n"
     "go.sum" (str "example.invalid/x v1.0.0 " hash "\nexample.invalid/x v1.0.0/go.mod " hash "\n")}))

(def ^:private uses-x (test-file "lib" ["example.invalid/x"] "func TestX(t *testing.T) { x.F() }"))

(deftest a-dependency-is-missing
  (when-let [analyzer (shop/build-analyzer!)]
    (let [off {"GOPROXY" "off"}
          missing "a dependency of the project is missing: "]
      (testing "a module that cannot be fetched"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" uses-x))]
          (not-run root (go-run root off)
                   (str "murmuration: not run, " missing "the module of example.invalid/x")
                   "go mod download" "module lookup disabled by GOPROXY=off")))
      (testing "a package that no module of go.mod has"
        (let [root (module! analyzer {"lib/lib_test.go" uses-x})]
          (not-run root (go-run root off)
                   (str missing "no module of go.mod has the package example.invalid/x")
                   "go get example.invalid/x" "no required module provides package")))
      (testing "vendor without the module"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" passes "vendor/modules.txt" "# example.invalid/y v1.0.0\n"))]
          (not-run root (go-run root off)
                   (str missing "vendor does not hold what go.mod requires") "go mod vendor" "inconsistent vendoring")))
      (testing "vendor without the package"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" uses-x "vendor/modules.txt" "# example.invalid/x v1.0.0\n## explicit\n"))]
          (not-run root (go-run root off)
                   (str missing "vendor does not hold the package example.invalid/x") "run go mod vendor" "cannot find module providing package example.invalid/x")))
      (testing "only a package without tests needs it: the tests ran, the run is not green"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" passes
                                            "cmd/main.go" "package main\n\nimport \"example.invalid/x\"\n\nfunc main() { x.F() }\n"))
              r (go-run root off)]
          (not-run root r (str "the module could not be compiled, " missing) "go mod download" "GOPROXY=off")
          (is (str/includes? (:out r) "--- PASS: TestA"))))
      (testing "and another package without tests does not compile: both are said, and the code is 1"
        (doseq [[label files] {"assembly" {"d/d.go" "package d\n\nfunc G()\n" "d/d.s" "TEXT ·G(SB),4,$0\n\tNOSUCHOP\n\tRET\n"}
                               "generated code" {"d/d.go" "package d\n\n//line grammar.y:12\nvar X int = \"s\"\n"}
                               "no file for this system" {"a/a.go" "//go:build never\n\npackage a\n" "d/d.go" "package d\n\nimport _ \"m/a\"\n"}
                               "a package of Go that does not exist" {"d/d.go" "package d\n\nimport _ \"strigns\"\n"}}]
          (testing label
            (let [root (module! analyzer (merge needs-x files
                                                {"lib/lib_test.go" passes
                                                 "cmd/main.go" "package main\n\nimport \"example.invalid/x\"\n\nfunc main() { x.F() }\n"}))
                  r (go-run root off)]
              (is (= 1 (:code r)) (:err r))
              (is (str/includes? (:err r) "murmuration: the module does not compile"))
              (is (str/includes? (:err r) (str missing "the module of example.invalid/x")))
              (is (nil? (baseline/load root)))))))
      (testing "a module below the path of the project's own one"
        (let [below "corp.example/one/api"
              root (module! analyzer {"go.mod" (str "module corp.example/one\n\ngo 1.24\n\nrequire " below " v1.0.0\n")
                                      "go.sum" (str/replace (needs-x "go.sum") "example.invalid/x" below)
                                      "lib/lib_test.go" (test-file "lib" [below] "func TestX(t *testing.T) { api.F() }")})]
          (not-run root (go-run root off) (str missing "the module of " below) "go mod download" "GOPROXY=off")))
      (testing "a module that git cannot fetch"
        (let [module "github.com/no-such/x"
              root (module! analyzer {"go.mod" (str "module m\n\ngo 1.24\n\nrequire " module " v1.0.0\n")
                                      "go.sum" (str/replace (needs-x "go.sum") "example.invalid/x" module)
                                      "lib/lib_test.go" (test-file "lib" [module] "func TestX(t *testing.T) { x.F() }")})]
          (not-run root (go-run root {"GOPROXY" "direct" "GONOSUMDB" "*" "GIT_TERMINAL_PROMPT" "0" "GIT_CONFIG_COUNT" "1"
                                      "GOMODCACHE" (str (shop/temp-dir "murmuration-go-modules"))
                                      "GIT_CONFIG_KEY_0" "url.file:///nowhere/.insteadOf" "GIT_CONFIG_VALUE_0" "https://github.com/"})
                   (str missing "the module " module) "access" "git ls-remote")))
      (testing "beside a test that passed"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" uses-x "ok/ok_test.go" (str/replace passes "package lib" "package ok")))]
          (not-run root (go-run root off)
                   (str "1 of 2 selected tests not run, " missing) "go mod download" "GOPROXY=off")))
      (testing "beside a test that failed: both are said, and the code is 1"
        (let [root (module! analyzer (assoc needs-x "lib/lib_test.go" uses-x
                                            "bad/bad_test.go" (test-file "bad" [] "func TestBad(t *testing.T) { t.Fatal(\"broken\") }")))
              r (go-run root off)]
          (is (= 1 (:code r)))
          (is (str/includes? (:out r) "--- FAIL: TestBad"))
          (is (str/includes? (:err r) (str "murmuration: 1 of 2 selected tests not run, " missing)))
          (is (nil? (baseline/load root))))))))

(deftest an-error-of-the-project-beside-something-missing
  (when-let [analyzer (shop/build-analyzer!)]
    (let [b-test (fn [imports body] {"b/b_test.go" (test-file "b" imports (str "func TestB(t *testing.T) { " body " }"))})
          module-1-23 {"go.mod" "module m\n\ngo 1.23\n"}
          no-cc {"GOPROXY" "off" "CGO_ENABLED" "1" "CC" "/nowhere/cc"}
          compiler "a program is missing: the C compiler /nowhere/cc"
          module "a dependency of the project is missing: the module of example.invalid/x"
          uses-cgo (assoc module-1-23 "c/c.go" "package c\n\n// int f() { return 1; }\nimport \"C\"\n\nfunc F() int { return int(C.f()) }\n")
          leaves {"a/a_test.go" (test-file "a" ["os"] "func TestMain(m *testing.M) { println(\"no database\"); os.Exit(3) }\n" "func TestA(t *testing.T) {}")}
          b-x (merge (update needs-x "go.mod" str/replace "go 1.24" "go 1.23") (b-test ["example.invalid/x"] "x.F()"))
          b-c (merge uses-cgo (b-test ["m/c"] "c.F()"))
          b-cd (merge uses-cgo (b-test ["m/c" "m/d"] "c.F(); d.G()"))]
      (doseq [[label files env missing said]
              [["a type error" (assoc b-cd "d/d.go" "package d\n\nfunc G() {}\n\nvar X int = \"s\"\n") no-cc compiler "  d/d.go:5:13: "]
               ["an error of the assembler" (assoc b-cd "d/d.go" "package d\n\nfunc G()\n" "d/d.s" "TEXT ·G(SB),4,$0\n\tNOSUCHOP\n\tRET\n")
                no-cc compiler "NOSUCHOP"]
               ["a TestMain that leaves, and a module" (merge b-x leaves) {"GOPROXY" "off"} module "did not run the selected test: m/a.TestA\n"]
               ["a TestMain that leaves, and the C compiler" (merge b-c leaves) no-cc compiler "did not run the selected test: m/a.TestA\n"]
               ["the same with the build output as text" (merge b-x leaves) {"GOPROXY" "off" "GODEBUG" "gotestjsonbuildtext=1"}
                module "did not run the selected test: m/a.TestA\n"]]
              beside? [true false]]
        (testing (str label (when beside? ", beside a package that passed"))
          (let [root (module! analyzer (cond-> files beside? (assoc "p/p_test.go" (str/replace passes "package lib" "package p"))))
                r (go-run root env)
                own (str/join "\n" (own-words (:err r)))]
            (is (= 1 (:code r)) (:err r))
            (is (str/includes? own said) own)
            (is (str/includes? own missing) own)
            (is (nil? (baseline/load root)))))))))

(def ^:private two
  "A module of the project beside m, whose package old was renamed to new."
  {"two/go.mod" "module corp.example/two\n\ngo 1.24\n"
   "two/new/new.go" "package new\n\nfunc F() {}\n"})

(def ^:private uses-two
  (test-file "lib" ["corp.example/two/old"] "func TestA(t *testing.T) { old.F() }"))

(deftest a-project-that-does-not-compile-is-red
  (when-let [analyzer (shop/build-analyzer!)]
    (doseq [[label text said files env]
            [["a type error" (test-file "lib" [] "func TestA(t *testing.T) { var x int = \"s\"; _ = x }") "lib/lib_test.go:7:"]
             ["a package of the module that is not there" (test-file "lib" ["m/gone"] "func TestA(t *testing.T) { gone.F() }") "m/gone"]
             ["the same with -mod=mod" (test-file "lib" ["m/gone"] "func TestA(t *testing.T) { gone.F() }") "m/gone" {} {"GOFLAGS" "-mod=mod"}]
             ["a type error whose text holds a message of go"
              (test-file "lib" [] "func hint() int { return \"go: -race requires cgo\" }\n" "func TestA(t *testing.T) { hint() }") "-race requires cgo"]
             ["a package of a sibling module in go.work" uses-two "corp.example/two/old"
              (assoc two "go.work" "go 1.24\n\nuse (\n\t.\n\t./two\n)\n")]
             ["a package of a module that a local replace names" uses-two "corp.example/two/old"
              (assoc two "go.mod" "module m\n\ngo 1.24\n\nrequire corp.example/two v0.0.0\n\nreplace corp.example/two => ./two\n")]]]
      (testing label
        (let [root (module! analyzer (merge {"lib/lib_test.go" text} files))
              r (go-run root (merge {"GOPROXY" "off"} env))
              [sentence & more] (own-words (:err r))]
          (is (= 1 (:code r)) (:err r))
          (is (= "murmuration: go test did not run the selected test: m/lib.TestA" sentence))
          (is (some #(str/includes? % said) more) "the lines of go follow the sentence")
          (is (not (str/includes? (:err r) "is missing")))
          (is (nil? (baseline/load root))))))))
