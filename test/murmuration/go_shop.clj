(ns murmuration.go-shop
  "What the Go tests share: a copy of examples/shop-go in a git repository, the
  analyzer's recorded JSON and edits of it, a stand-in for the shell, and the
  real analyzer where there is a go program."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def shop-go (io/file "examples/shop-go"))

(def fixture "test/fixtures/shop-go-graph.json")

(defn temp-dir [prefix]
  (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(defn files-of [dir]
  (let [root (.toPath dir)]
    (into {} (for [^java.io.File f (file-seq dir)
                   :let [path (str (.relativize root (.toPath f)))]
                   :when (and (.isFile f) (not (str/starts-with? path ".")))]
               [path (slurp f)]))))

(defn git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn put-file!
  "Write `text` to `path` under `root`, making the parent directories."
  [root path text]
  (let [f (io/file root path)]
    (io/make-parents f)
    (spit f text)))

(defn copy!
  "examples/shop-go in a temporary git repository, with `extra` (path -> text)
  written over it, committed; returns {:root :files}."
  ([] (copy! {}))
  ([extra]
   (let [root (temp-dir "murmuration-go-plan")
         files (merge (files-of shop-go) extra)]
     (doseq [[p text] files] (put-file! root p text))
     (git! root "init" "-q")
     (git! root "add" ".")
     (git! root "commit" "-q" "-m" "shop-go")
     {:root root :files files})))

(defn module!
  "A committed Go module `m` with `files`; `edn` goes into its murmuration.edn."
  [analyzer files & [edn]]
  (let [root (temp-dir "murmuration-go-module")]
    (doseq [[path text] (merge {"go.mod" "module m\n\ngo 1.24\n"
                                "murmuration.edn" (pr-str (merge {:analyzer [analyzer]} edn))}
                               files)]
      (put-file! root path text))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "m")
    root))

(defn test-file
  "A Go test file of package `pkg` that imports `imports` and holds `body`."
  [pkg imports & body]
  (str "package " pkg "\n\nimport (\n"
       (str/join (for [i (sort (cons "testing" imports))] (str "\t" (pr-str i) "\n")))
       ")\n\n" (str/join "\n" body) "\n"))

(defn fixture-map []
  (json/parse-string (slurp fixture) false))

(defn edit-subject
  "The fixture JSON text with the body of subject `id` replaced by `new-body`."
  [id new-body]
  (json/generate-string
   (update (fixture-map) "subjects"
           (partial mapv #(if (= id (get % "id")) (assoc % "body" new-body) %)))))

(defn add-subject
  "The fixture JSON text with one subject map (string keys) added."
  [subject]
  (json/generate-string (update (fixture-map) "subjects" conj subject)))

(defn with-stub-shell
  "Run `f` with the shell stood in: git and tar reach the real shell, `go
  version` answers `:version`, a go test call answers `:go-test` (a function
  of argv returning {:exit :out :err}), a go list call, which compiles the
  module, `:go-build` (the same, one that passes unless given), the calls that
  vet the module pass, and any other call is the analyzer,
  which answers `:new-text` (the fixture unless given) on the working tree and
  the recorded fixture on the old checkout (`-dir` under a `/old` directory)."
  [{:keys [new-text version go-test go-build]} f]
  (let [real shell/sh
        old-text (slurp fixture)
        new-text (or new-text old-text)
        version (or version "go version go1.27.5 linux/amd64\n")]
    (with-redefs [shell/sh (fn [& args]
                             (cond
                               (contains? #{"git" "tar"} (first args)) (apply real args)
                               (= ["go" "version"] (take 2 args)) {:exit 0 :out version :err ""}
                               (= ["go" "env"] (take 2 args)) {:exit 0 :out "{\"GOFLAGS\": \"\"}\n" :err ""}
                               (= ["go" "vet"] (take 2 args)) {:exit 0 :out "" :err ""}
                               (= ["go" "test" "-n"] (take 3 args))
                               {:exit 0 :out "" :err "/go/tool/vet -printf $WORK/b001/vet.cfg\n"}
                               (= ["go" "test"] (take 2 args))
                               (go-test (vec (take-while #(not (keyword? %)) args)))
                               (= ["go" "list"] (take 2 args))
                               ((or go-build (constantly {:exit 0 :out "" :err ""}))
                                (vec (take-while #(not (keyword? %)) args)))
                               :else
                               (let [dir (str (second (drop-while #(not= "-dir" %) args)))]
                                 {:exit 0
                                  :out (if (str/includes? dir "/old") old-text new-text)
                                  :err ""})))]
      (f))))

(defn asked-packages
  "The packages of a go test call: what follows the -run pattern, up to a flag."
  [argv]
  (vec (take-while #(not (str/starts-with? % "-")) (drop 2 (drop-while #(not= "-run" %) argv)))))

(defn asked-names
  "The test names in the -run pattern of a go test call."
  [argv]
  (let [pattern (str (second (drop-while #(not= "-run" %) argv)))]
    (vec (sort (re-seq #"\w+" pattern)))))

(def ^:private shop-tests
  "The tests of shop-go in the recorded graph, package -> names."
  (delay
    (let [{:strs [tests subjects]} (fixture-map)]
      (reduce (fn [acc {:strs [module name]}]
                (update acc (cond-> module (str/ends-with? module ".test") (subs 0 (- (count module) 5)))
                        (fnil conj #{}) name))
              {} (filter #(contains? (set tests) (get % "id")) subjects)))))

(defn asked
  "What the go test call `argv` runs in shop-go, package -> sorted names: go
  looks for each name in each of the packages."
  [argv]
  (into {} (for [pkg (asked-packages argv)]
             [pkg (filterv (get @shop-tests pkg #{}) (asked-names argv))])))

(defn go-test-json
  "What go test -json prints for the call `argv` in shop-go: every test it runs
  reports run, then `action` (\"pass\" unless given), or skip for a name in `skip`."
  [argv & {:keys [skip action] :or {action "pass"}}]
  (str (str/join "\n" (for [[pkg names] (asked argv)
                            n names
                            a ["run" (if (contains? (set skip) n) "skip" action)]]
                        (json/generate-string {:Action a :Package pkg :Test n})))
       "\n"))

(def go-env
  "The environment of the real go calls: this one with a GOCACHE of its own,
  which is deleted when the JVM ends."
  (delay
    (let [dir (temp-dir "murmuration-go-build")]
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. #(doseq [f (reverse (file-seq dir))] (io/delete-file f true))))
      {:dir dir
       :env (assoc (into {} (System/getenv))
                   "GOCACHE" (.getAbsolutePath (io/file dir "gocache")))})))

(def ^:private analyzer
  "The path of the analyzer built from adapters/go, or nil without a go program."
  (delay
    (let [{:keys [dir env]} @go-env
          exe (.getAbsolutePath (io/file dir "murmuration-go"))
          {:keys [exit out err]}
          (try
            (shell/sh "go" "build" "-o" exe "."
                      :dir (.getAbsolutePath (io/file "adapters/go")) :env env)
            (catch java.io.IOException e
              (when-not (str/blank? (System/getenv "CI"))
                (throw (ex-info (str "go build of the analyzer could not start (a go toolchain is required): "
                                     (or (ex-message e) (str e)))
                                {})))))]
      (cond
        (nil? exit) nil
        (zero? exit) exe
        :else (throw (ex-info (str "go build of the analyzer failed: " err out) {:exit exit}))))))

(def ^:private cgo?
  "Does go build with cgo here? It does not when it finds no C compiler."
  (delay (= "1" (str/trim (:out (shell/sh "go" "env" "CGO_ENABLED" :env (:env @go-env)))))))

(defn c-compiler?
  "Is there a C compiler for go, as -race needs? Without one the test prints one
  line \"skipped: no C compiler\" and goes on, unless CI is set: there it is an
  error, as for a missing go."
  []
  (cond
    @cgo? true
    (str/blank? (System/getenv "CI")) (println "skipped: no C compiler")
    :else (throw (ex-info "go finds no C compiler, which the tests with -race need" {}))))

(defn build-analyzer!
  "The absolute path of the analyzer, built once from adapters/go, or nil when
  the go program cannot be started: then the test prints one line \"skipped: no
  go program\" and passes, unless CI is set, where a missing go stays an error.
  A go build that starts and fails is an error."
  []
  (or @analyzer
      (println "skipped: no go program")))
