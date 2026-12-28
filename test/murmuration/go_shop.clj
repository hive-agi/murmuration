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
  of argv returning {:exit :out :err}), and any other call is the analyzer,
  which answers `:new-text` (the fixture unless given) on the working tree and
  the recorded fixture on the old checkout (`-dir` under a `/old` directory)."
  [{:keys [new-text version go-test]} f]
  (let [real shell/sh
        old-text (slurp fixture)
        new-text (or new-text old-text)
        version (or version "go version go1.27.5 linux/amd64\n")]
    (with-redefs [shell/sh (fn [& args]
                             (cond
                               (contains? #{"git" "tar"} (first args)) (apply real args)
                               (= ["go" "version"] (take 2 args)) {:exit 0 :out version :err ""}
                               (= ["go" "test"] (take 2 args))
                               (go-test (vec (take-while #(not (keyword? %)) args)))
                               :else
                               (let [dir (str (second (drop-while #(not= "-dir" %) args)))]
                                 {:exit 0
                                  :out (if (str/includes? dir "/old") old-text new-text)
                                  :err ""})))]
      (f))))

(defn asked-names
  "The test names in the -run pattern of a go test call."
  [argv]
  (let [pattern (str (second (drop-while #(not= "-run" %) argv)))]
    (vec (sort (re-seq #"\w+" pattern)))))

(defn go-test-json
  "What go test -json prints for the call `argv`: every name asked for reports
  run, then `action` (\"pass\" unless given), or skip for a name in `skip`."
  [argv & {:keys [skip action] :or {action "pass"}}]
  (let [pkg (last argv)]
    (str (str/join "\n" (for [n (asked-names argv)
                              a ["run" (if (contains? (set skip) n) "skip" action)]]
                          (json/generate-string {:Action a :Package pkg :Test n})))
         "\n")))

(defn build-analyzer!
  "Build adapters/go into a temp binary with a private GOCACHE and return its
  absolute path, or nil when the go program cannot be started: then the test
  prints one line \"skipped: no go program\" and passes, unless CI is true,
  where a missing go stays an error. A go build that starts and fails is an
  error."
  []
  (let [dir (temp-dir "murmuration-go-build")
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
