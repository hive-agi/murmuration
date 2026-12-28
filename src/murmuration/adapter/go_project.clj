(ns murmuration.adapter.go-project
  "The Go project adapter: what murmuration.run needs to know about a project
  whose module is go.mod and whose tests run with go test.

  `adapter` is the map of functions murmuration.run calls:
    :language   :go
    :settings   the Go part of the settings, with the :aside, :key and
                :go-flags of murmuration.edn
    :dirs       the directories the graph covers, relative to root: [\".\"]
    :prepare    nothing to export: the analyzer loads the whole module
    :analyze    the analyzer program's JSON graph of one checkout, its
                interface and body texts hashed into subjects
    :source?    a .go file outside vendor
    :unchanged? no Go file is unchanged when its text changed: false
    :test-name  the test function as a symbol: package.TestName
    :run-tests  go test per package, -run anchored on the selected names"
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [malli.core :as m]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.subject :as subject]))

(def language :go)

(defn- one-line [t]
  (-> (or (ex-message t) (str t))
      (str/replace #"\s+" " ")
      str/trim))

(defn- setting-vector
  "A vector of strings from an EDN value: keywords become their name, nil is
  empty, blank strings are dropped."
  [v]
  (vec (keep (fn [x]
               (let [s (cond (keyword? x) (name x) (string? x) x (some? x) (str x) :else nil)
                     s (some-> s str/trim)]
                 (when (seq s) s)))
             (if (sequential? v) v (if (some? v) [v] [])))))

(defn- settings
  "Where the source and the tests of the Go module in `root` are. `edn` is
  the content of murmuration.edn, or nil when there is none. :go-flags are
  passed to go test unchanged. :packages is not a setting: the plan decides
  the packages." 
  [_root edn]
  {:tags (setting-vector (:tags edn))
   :analyzer (let [a (setting-vector (:analyzer edn))]
               (if (seq a) a ["murmuration-go"]))
   :aside (or (:aside edn) [])
   :key (vec (distinct (map str (or (:key edn) []))))
   :go-flags (setting-vector (:go-flags edn))})

(defn- dirs [_settings] ["."])

(defn- prepare [_] {})

(defn- subject-kind [s]
  (let [k (keyword (or s ""))]
    (when-not (some #{k} subject/kinds)
      (throw (ex-info (str "murmuration: the Go analyzer printed an unknown subject kind \"" s "\"") {})))
    k))

(defn- edge-of [e]
  (cond-> {:from (:from e) :to (:to e)
           :kind (keyword (:kind e))
           :on (keyword (:on e))
           :source (keyword (:source e))}
    (:confidence e) (assoc :confidence (keyword (:confidence e)))))

(defn- keyword-keys [m]
  (when (map? m)
    (into {} (map (fn [[k v]] [(keyword k) v]) m))))

(defn parse-json
  "The analyzer's JSON text as the map ->graph takes: the keys of the graph,
  its subjects and its edges become keywords, while the keys of :bounds
  (package import paths) stay strings. A text that is not a JSON object
  answers nil."
  [text]
  (let [data (json/parse-string text false)]
    (when (map? data)
      (let [kw (keyword-keys data)]
        (cond-> kw
          (sequential? (:subjects kw)) (update :subjects (partial mapv keyword-keys))
          (sequential? (:edges kw)) (update :edges (partial mapv keyword-keys)))))))

(defn ->graph
  "The neutral graph of the analyzer's JSON, as a map of keyword keys (what
  parse-json reads; :bounds keeps its string keys). Interface and body texts
  are hashed into subjects by murmuration.subject; bounds pass through.
  Throws one clear line when the shape is not a graph, when two subjects
  share an id, or when a test id names no subject."
  [data]
  (when-not (and (map? data)
                 (int? (:format_version data))
                 (contains? data :subjects)
                 (sequential? (:subjects data))
                 (contains? data :edges)
                 (sequential? (:edges data)))
    (throw (ex-info "murmuration: the Go analyzer printed no graph: a graph needs format_version, subjects and edges"
                    {:keys (when (map? data) (sort (keys data)))})))
  (let [subjects (mapv (fn [s]
                         (subject/make
                          {:id (:id s)
                           :kind (subject-kind (:kind s))
                           :lang (str (or (:lang s) "go"))
                           :module (:module s)
                           :name (:name s)
                           :file (:file s)
                           :interface (or (:interface s) "")
                           :body (or (:body s) "")}))
                       (:subjects data))
        ids (map :id subjects)
        dups (->> (frequencies ids) (filter #(> (val %) 1)) (map key) sort)
        _ (when (seq dups)
            (throw (ex-info (str "murmuration: the Go analyzer printed duplicate subject id "
                                 (first dups) (when (> (count dups) 1) (str " (and " (dec (count dups)) " more)")))
                            {:duplicates (vec dups)})))
        test-ids (mapv str (or (:tests data) []))
        orphan (->> test-ids (remove (set ids)) sort first)
        _ (when orphan
            (throw (ex-info (str "murmuration: the Go analyzer printed test id without a subject: " orphan)
                            {:test orphan})))
        g (edges/graph
           {:lang (str (or (:lang data) "go"))
            :subjects subjects
            :edges (mapv edge-of (:edges data))
            :tests test-ids
            :unresolved (vec (or (:unresolved data) []))
            :bounds (:bounds data)
            :source-tool {:name "murmuration-go"}})]
    (when-not (edges/valid-graph? g)
      (throw (ex-info "murmuration: the Go analyzer printed an invalid graph"
                      {:errors (some->> (m/explain edges/Graph g) (take 3)
                                        (mapv #(pr-str (select-keys % [:path :in :type :value]))))})))
    g))

(defn- analyze
  "Run the analyzer program with -dir and -tags and read its JSON into a
  graph. A program that is missing, exits non-zero or prints no valid graph is
  an exception with one clear line: never an empty graph."
  [{:keys [root settings]}]
  (let [analyzer (vec (:analyzer settings))
        cmd (into analyzer ["-dir" (str root) "-tags" (str/join "," (:tags settings))])
        result (try
                 (apply shell/sh cmd)
                 (catch Exception e
                   (throw (ex-info (str "murmuration: the Go analyzer " (first analyzer)
                                        " could not be run: " (one-line e))
                                   {:analyzer analyzer :root (str root)}))))
        {:keys [exit out err]} result]
    (when-not (zero? exit)
      (throw (ex-info (str "murmuration: the Go analyzer failed (exit " exit "): "
                           (let [e (one-line (if (str/blank? err) out err))]
                             (if (seq e) e "no output")))
                      {:analyzer analyzer :exit exit})))
    (when (str/blank? out)
      (throw (ex-info "murmuration: the Go analyzer printed no output, so there is no graph"
                      {:analyzer analyzer})))
    (let [data (try
                 (parse-json out)
                 (catch Exception e
                   (throw (ex-info (str "murmuration: the Go analyzer printed no valid JSON: " (one-line e))
                                   {:analyzer analyzer}))))]
      (try
        (->graph data)
        (catch clojure.lang.ExceptionInfo e
          (throw (ex-info (ex-message e) (merge {:analyzer analyzer} (ex-data e)))))))))

(defn nested-module?
  "Is `path` (relative to `root`) inside a directory strictly below `root`
  that holds its own go.mod? Such a file belongs to another module, is not
  in this module's graph, and must count as an unknown path: everything runs,
  never a silent empty change."
  [root path]
  (let [root-c (.getCanonicalPath (io/file root))
        start (.getParentFile (.getCanonicalFile (io/file root path)))
        sep java.io.File/separator]
    (boolean
     (loop [^java.io.File d start]
       (when d
         (let [c (.getCanonicalPath d)]
           (cond
             (or (= c root-c) (not (str/starts-with? c (str root-c sep)))) false
             (.isFile (io/file d "go.mod")) true
             :else (recur (.getParentFile d)))))))))

(defn- strip-comment
  "Drop a // comment from `line`, outside double quotes."
  [line]
  (let [sb (StringBuilder.)]
    (loop [i 0 in-q false]
      (when (< i (count line))
        (let [c (.charAt ^String line i)]
          (if in-q
            (do (.append sb c)
                (if (= c \") (recur (inc i) false) (recur (inc i) true)))
            (cond
              (and (= c \/) (< (inc i) (count line)) (= \/ (.charAt ^String line (inc i)))) nil
              (= c \") (do (.append sb c) (recur (inc i) true))
              :else (do (.append sb c) (recur (inc i) false)))))))
    (.toString sb)))

(defn- tokens
  "Whitespace-separated tokens of `s`; a double-quoted token stays one token
  with its quotes removed."
  [s]
  (let [m (re-matcher #"\"([^\"]*)\"|(\S+)" s)]
    (loop [acc []]
      (if (.find m)
        (recur (conj acc (if (.group m 1) (.group m 1) (.group m 2))))
        acc))))

(defn- lines-of
  "The non-blank lines of `file` with comments dropped, or nil when absent."
  [^java.io.File file]
  (when (and file (.isFile file))
    (->> (str/split-lines (slurp file))
         (map strip-comment)
         (remove str/blank?)
         vec)))

(defn- replace-targets
  "The target tokens after => of every replace line of a go.mod or go.work
  whose target has no version after it (a local directory). Handles the
  single-line and the grouped `replace ( ... )` form, bare or quoted."
  [lines]
  (loop [ls lines in-block? false acc []]
    (if-let [line (first ls)]
      (let [ts (vec (tokens line))]
        (cond
          in-block?
          (if (= ")" (first ts))
            (recur (rest ls) false acc)
            (let [i (.indexOf ts "=>")]
              (recur (rest ls) true
                     (if (and (>= i 0) (= (inc i) (dec (count ts))))
                       (conj acc (nth ts (inc i)))
                       acc))))

          (or (= "replace" (first ts)) (= "replace(" (first ts)))
          (let [r (if (= "replace(" (first ts)) (cons "(" (rest ts)) (rest ts))]
            (if (= "(" (first r))
              (recur (rest ls) true acc)
              (let [rv (vec r)
                    i (.indexOf rv "=>")]
                (recur (rest ls) false
                       (if (and (>= i 0) (= (inc i) (dec (count rv))))
                         (conj acc (nth rv (inc i)))
                         acc)))))

          :else (recur (rest ls) in-block? acc)))
      acc)))

(defn- use-dirs
  "The directory tokens of every use directive of a go.work file, single or
  grouped."
  [lines]
  (loop [ls lines in-block? false acc []]
    (if-let [line (first ls)]
      (let [ts (vec (tokens line))]
        (cond
          in-block?
          (if (= ")" (first ts))
            (recur (rest ls) false acc)
            (recur (rest ls) true (into acc ts)))

          (or (= "use" (first ts)) (= "use(" (first ts)))
          (let [r (if (= "use(" (first ts)) (cons "(" (rest ts)) (rest ts))]
            (if (= "(" (first r))
              (recur (rest ls) true acc)
              (recur (rest ls) false (into acc r))))

          :else (recur (rest ls) in-block? acc)))
      acc)))

(defn- local-path?
  "A replace or use target that names a local directory: rooted or dot-prefixed."
  [t]
  (boolean
   (and (string? t)
        (or (str/starts-with? t ".") (str/starts-with? t "/") (str/starts-with? t "\\")
            (re-find #"^[A-Za-z]:[\\/]" t)))))

(defn- under-root? [root-c abs]
  (let [sep java.io.File/separator]
    (or (= abs root-c) (str/starts-with? abs (str root-c sep)))))

(defn- outside-target
  "The first local `target` (resolved against `base`) that lies outside root,
  else nil."
  [root-c base targets]
  (some (fn [t]
          (when (local-path? t)
            (let [abs (.getCanonicalPath (io/file (io/file base) t))]
              (when-not (under-root? root-c abs) t))))
        targets))

(defn- local-replace-outside
  "The first `replace ... => <local dir>` target of go.mod under `root` that
  is a local directory outside `root`, else nil. A versioned replace (a module
  path on the right) is not a local directory; a quoted target counts like a
  bare one."
  [root root-c]
  (let [f (io/file root "go.mod")]
    (outside-target root-c root (replace-targets (lines-of f)))))

(defn- go-work-file
  "The go.work file that applies to `root`, or nil. GOWORK=off means none;
  GOWORK=<path> names one; otherwise the go command walks up from `root`
  itself to the file system root and the first go.work found applies."
  [root env]
  (let [g (some-> (get env "GOWORK") str str/trim)]
    (cond
      (= g "off") nil
      (str/blank? g) (loop [^java.io.File d (.getCanonicalFile (io/file root))]
                       (when d
                         (let [f (io/file d "go.work")]
                           (if (.isFile f) f (recur (.getParentFile d))))))
      :else (let [f (io/file g)]
              (when (.isFile f) f)))))

(defn outside-build?
  "Why this module's build reaches outside `root`, as {:reason string :because
  string}, or nil. git/changed-paths sees only paths below root, so a change
  out there is invisible and everything must run when:
    - go.mod has a replace whose target is a local directory outside root;
    - the go.work file that applies (GOWORK, or the nearest one found walking
      up from root to the file system root) lies outside root; or
    - that go.work has a use or replace naming a directory outside root.
  `env` is the environment map; GOWORK=off means no go.work, GOWORK=<path>
  means that file."
  ([root] (outside-build? root (System/getenv)))
  ([root env]
   (let [root-c (str/replace (.getCanonicalPath (io/file root)) #"/$" "")
         rep (local-replace-outside root root-c)]
     (cond
       rep
       {:reason (str "go.mod has a replace to a local directory outside the module root: " rep)
        :because "go.mod"}

       :else
       (when-let [wf (go-work-file root env)]
         (let [wf-c (.getCanonicalPath wf)
               base (.getCanonicalFile (.getParentFile wf))
               base-c (.getCanonicalPath base)
               ls (lines-of wf)
               out (outside-target root-c base (concat (use-dirs ls) (replace-targets ls)))]
           (cond
             out
             {:reason (str "the go.work file " wf-c " names a directory outside the module root: " out)
              :because "go.work"}

             (not (under-root? root-c base-c))
             {:reason (str "a go.work file outside the module root applies to this build: " wf-c)
              :because "go.work"})))))))

(declare source?)

(defn analysed?
  "Is `path` a Go source file of the module at `root` that the graph covers?
  A .go file below a nested module (its own go.mod), and a path whose
  canonical file lies outside `root` (a symbolic link out), is never analysed:
  it counts as unknown so a change to it runs everything."
  [root path]
  (and (source? path)
       (not (nested-module? root path))
       (let [root-c (.getCanonicalPath (io/file root))
             f-c (.getCanonicalPath (io/file root path))
             sep java.io.File/separator]
         (or (= f-c root-c)
             (str/starts-with? f-c (str root-c sep))))))

(defn- source? [path]
  (boolean
   (and (string? path)
        (str/ends-with? path ".go")
        (not (or (str/starts-with? path "vendor/")
                 (str/includes? path "/vendor/"))))))

(def ^:private build-files
  "Files of the module definition and dependency locks the Go build reads itself."
  #{"go.mod" "go.sum" "go.work" "go.work.sum"})

(def ^:private native-exts
  "Native build inputs the Go build compiles or links beside the Go source."
  #{".s" ".S" ".syso" ".c" ".cc" ".cpp" ".cxx" ".h" ".hh" ".hpp"
    ".m" ".f" ".F" ".for" ".f90" ".swig" ".swigcxx"})

(defn- in-testdata? [path]
  (boolean (some #(= "testdata" %) (str/split path #"/"))))

(defn build-input?
  "Is `path` (relative to `root`, or an exported old checkout) a path the Go
  build reads itself? Such a path is never made known by a file subject: it is
  unknown, so a change to it runs everything. They are go.mod, go.sum, go.work,
  go.work.sum, everything below vendor/, every .go file analysed? refuses, and
  every native source file outside testdata, its extension read from the last
  dot of the path."
  [root path]
  (boolean
   (and (string? path)
        (or (contains? build-files (last (str/split path #"/")))
            (str/starts-with? path "vendor/")
            (str/includes? path "/vendor/")
            (and (str/ends-with? path ".go") (not (analysed? root path)))
            (and (contains? native-exts (let [i (str/last-index-of path ".")]
                                          (when (and i (pos? i))
                                            (subs path i))))
                 (not (in-testdata? path)))))))

(defn- unchanged? [_root _since _settings _path] false)

(defn- state
  "What a go test run depends on beside the files, the tags and the key: the
  flags passed to it and the output of `go version`, asked in `root` because
  the go.mod there may name another toolchain. A go version that cannot be
  read is an exception with one clear line."
  [root settings]
  (let [failed #(throw (ex-info (str "murmuration: go version failed: " %) {:root (str root)}))
        {:keys [exit out err]} (try (shell/sh "go" "version" :dir (str root))
                                    (catch java.io.IOException e (failed (one-line e))))]
    (when-not (and (zero? exit) (not (str/blank? out)))
      (failed (str/trim (str/replace (str err) #"\s+" " "))))
    {:go-flags (vec (:go-flags settings))
     :go-version (str/trim out)}))

(defn- package-of [module]
  (if (str/ends-with? module ".test")
    (subs module 0 (- (count module) 5))
    module))

(defn- test-name
  "A test subject as a symbol whose printed form is package.TestName: the
  package go test runs and the top-level test function. The package is an
  import path with slashes, so the symbol carries the whole string as its
  name (no Clojure namespace split): shop-go/price.TestWithTax."
  [s]
  (let [pkg (package-of (str (or (:module s) "")))
        nm (str (or (:name s) (:module s)))]
    (symbol nil (if (seq pkg) (str pkg "." nm) nm))))


(defn- split-test-name
  "A test name symbol as [package test-name]. A Go test name is a printed
  symbol \"<import path>.<TestName>\": the last dot splits it."
  [sym]
  (let [s (str sym)
        i (str/last-index-of s ".")]
    (if (and i (pos? i))
      [(subs s 0 i) (subs s (inc i))]
      [s s])))

(defn- run-pattern
  "The anchored -run pattern of `tests`: ^(TestA|TestB)$."
  [tests]
  (str "^(" (str/join "|" (sort (distinct tests))) ")$"))

(defn- event-of
  "The event a line of go test -json holds, or nil when it holds none."
  [line]
  (let [event (try (json/parse-string line true) (catch Exception _ nil))]
    (when (map? event) event)))

(defn- pass-through
  "Print what go test wrote: the text its events carry and every line that is
  no event to stdout, its errors to stderr."
  [{:keys [out err]}]
  (doseq [line (when (seq out) (str/split-lines out))]
    (if-let [event (event-of line)]
      (print (or (:Output event) ""))
      (println line)))
  (flush)
  (when (seq err)
    (binding [*out* *err*] (print err) (flush))))

(defn- top-level-name
  "The name of a top-level test from a -json Test field: a subtest
  \"TestA/sub\" belongs to TestA."
  [t]
  (when (string? t)
    (let [i (str/index-of t "/")]
      (if i (subs t 0 i) t))))

(defn- json-events
  "The events go test -json printed; a line that holds none is left out."
  [text]
  (keep event-of (str/split-lines (or text ""))))

(defn outcome
  "What go test -json reported for one package: {:ran #{top-level names}
  :skipped #{names}} from its events. A test \"ran\" when it carries a pass,
  fail or skip event of its own; a test that only reported run did not finish
  (a panic ended the binary, or the test was dropped), whatever its subtests
  say. A test counts as skipped when it or one of its subtests was. The JSON
  keys keep their Go names (:Action, :Test)."
  [events]
  (reduce (fn [acc {:keys [Action Test]}]
            (let [n (top-level-name Test)]
              (cond-> acc
                (and n (= n Test) (contains? #{"pass" "fail" "skip"} Action)) (update :ran conj n)
                (and n (= "skip" Action)) (update :skipped conj n))))
          {:ran #{} :skipped #{}}
          events))

(defn- go-test
  "One go test call in `root` for `tests` of the package `pkg`; `how` is -run or
  -list, `before` the flags ahead of the project's own."
  [{:keys [root settings]} before how tests pkg]
  (let [argv (concat ["go" "test"] before (:go-flags settings)
                     ["-tags" (str/join "," (:tags settings)) how (run-pattern tests) pkg])]
    (try
      (apply shell/sh (concat argv [:dir (str root)]))
      (catch Exception e
        {:exit 1 :out "" :err (str "murmuration: go test could not be run: " (one-line e) "\n")}))))

(defn- only-compiled
  "Those of `tests` that go test compiles and never runs: examples without an
  Output comment, which it does not list. None when it cannot list."
  [seam tests pkg]
  (when-let [examples (seq (filter #(str/starts-with? % "Example") tests))]
    (let [{:keys [exit out]} (go-test seam [] "-list" examples pkg)]
      (when (zero? exit)
        (set (remove (set (str/split-lines (str out))) examples))))))

(defn- run-package
  "Run `tests` of the package `pkg` and compare them with what go test reports
  as run: {:exit n :missing [names] :skipped [names]}, the names with their
  package."
  [seam pkg tests]
  (let [result (go-test seam ["-json"] "-run" tests pkg)
        _ (pass-through result)
        {:keys [ran skipped]} (outcome (json-events (:out result)))
        missing (remove ran tests)
        missing (remove (or (only-compiled seam missing pkg) #{}) missing)
        full #(str pkg "." %)]
    {:exit (:exit result) :missing (map full missing) :skipped (map full skipped)}))

(defn run-tests
  "Run the selected test functions `names` (symbols \"<import path>.<Test>\")
  with go test -json, one call per package: go test -json <go-flags>
  -tags <tags> -run '^(TestA|TestB)$' <package> in `root`. A package with no
  selected test is not called at all; nothing is called with an empty -run
  pattern. What go test says is printed as it reads without -json.

  A selected test that go test does not report as run (pass, fail or skip) is
  an error naming it, except an example without an Output comment, which go
  test only compiles. Returns {:ok? bool :missing [name] :skipped [name]
  :error string-or-nil}."
  [{:keys [names] :as seam}]
  (let [results (vec (for [[pkg pairs] (sort-by key (group-by first (map split-test-name names)))]
                       (run-package seam pkg (map second pairs))))
        missing (vec (sort (mapcat :missing results)))
        error (when (seq missing)
                (str "murmuration: go test did not run the selected test"
                     (when (> (count missing) 1) "s")
                     ": " (str/join ", " missing)))]
    (when error
      (binding [*out* *err*]
        (println error)
        (flush)))
    {:ok? (and (every? (comp zero? :exit) results) (empty? missing))
     :missing missing
     :skipped (vec (sort (mapcat :skipped results)))
     :error error}))

(def adapter
  "The Go project adapter murmuration.run calls. :analysed? is a path the
  graph of revision `root` covers: a .go file outside vendor and outside any
  nested module (a directory below root with its own go.mod). :build-input?
  answers [root path] and is true for a path the Go build reads itself, which
  is never made known by a file subject. :test-parts answers the test subject's
  package and test name from the subject itself. :state is what a green run
  records beside the tree, the tags and the key, so Go runs are remembered."
  {:language language
   :settings settings
   :dirs dirs
   :prepare prepare
   :analyze analyze
   :source? source?
   :analysed? (fn [root path] (analysed? root path))
   :build-input? (fn [root path] (build-input? root path))
   :outside-build? (fn [root] (outside-build? root))
   :unchanged? unchanged?
   :state state
   :test-name test-name
   :test-parts (fn [s] [(package-of (str (or (:module s) ""))) (str (:name s))])
   :run-tests run-tests})
