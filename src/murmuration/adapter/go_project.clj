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
    :run-tests  go test, -run anchored on the selected names
                (murmuration.adapter.go-runner)
    :compile    compiles the whole module (murmuration.adapter.go-build)"
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [malli.core :as m]
            [murmuration.adapter.go-build :as build :refer [one-line]]
            [murmuration.adapter.go-cause :as go-cause]
            [murmuration.adapter.go-modules :as go-modules]
            [murmuration.adapter.go-runner :as runner]
            [murmuration.edges :as edges]
            [murmuration.outcome :as outcome]
            [murmuration.subject :as subject]))

(def language :go)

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
  passed to go test unchanged; one that cannot be used is an exception with one
  line. :packages is not a setting: the plan decides the packages."
  [_root edn]
  {:tags (setting-vector (:tags edn))
   :analyzer (let [a (setting-vector (:analyzer edn))]
               (if (seq a) a ["murmuration-go"]))
   :aside (or (:aside edn) [])
   :key (vec (distinct (map str (or (:key edn) []))))
   :go-flags (build/check-flags (setting-vector (:go-flags edn)))})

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
  (package import paths) and of :uncertain (subject ids) stay strings. A text
  that is not a JSON object answers nil."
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
                         (cond-> (subject/make
                                  {:id (:id s)
                                   :kind (subject-kind (:kind s))
                                   :lang (str (or (:lang s) "go"))
                                   :module (:module s)
                                   :name (:name s)
                                   :file (:file s)
                                   :interface (or (:interface s) "")
                                   :body (or (:body s) "")})
                           (:compiled_only s) (assoc :compiled-only? true)))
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
            :uncertain (:uncertain data)
            :bounds (:bounds data)
            :source-tool {:name "murmuration-go"}})]
    (when-not (edges/valid-graph? g)
      (throw (ex-info "murmuration: the Go analyzer printed an invalid graph"
                      {:errors (some->> (m/explain edges/Graph g) (take 3)
                                        (mapv #(pr-str (select-keys % [:path :in :type :value]))))})))
    g))

(defn- build-command
  "How to build the analyzer that `analyzer`, a command as a vector, names."
  [[program & more]]
  (str "in a checkout of the murmuration you use: cd adapters/go && go build -o "
       (if (and (nil? more) (re-find #"[/\\]" program)) program "~/.local/bin/murmuration-go")
       " ."))

(defn- analyzer-cause
  "The cause when `text`, what the analyzer said before it left with an error,
  names something missing or a program that does not fit, or nil."
  [root analyzer text]
  (let [line-with (fn [pattern] (first (filter #(re-find pattern %) (str/split-lines (str text)))))
        unfit (fn [missing said]
                {:category :program-unfit :missing missing :said said
                 :todo (str "build the analyzer again, " (build-command analyzer))})]
    ;; the flags murmuration gives it; another one is from :analyzer itself
    (if-let [said (line-with #"flag provided but not defined: -(?:old|dir|tags)$")]
      (unfit (str "the Go analyzer " (first analyzer) " is of another version of murmuration") said)
      (if-let [said (line-with #"requires newer Go version \S+ \(application built with ")]
        (unfit (str "the Go analyzer " (first analyzer) " was built with a go that is older than the module asks for") said)
        (first (go-cause/causes root text))))))

(defn- analyze
  "Run the analyzer program with -dir and -tags and read its JSON into a
  graph. A program that is missing, exits non-zero or prints no valid graph is
  an exception with one clear line: never an empty graph. `old?` says that
  `root` is an exported revision, where a package may not load because the
  files git ignores are not there."
  [{:keys [root settings old?]}]
  (let [analyzer (vec (:analyzer settings))
        cmd (cond-> (into analyzer ["-dir" (str root)
                                    "-tags" (str/join "," (build/analyzer-tags root settings))])
              old? (conj "-old"))
        result (try
                 (apply shell/sh cmd)
                 (catch Exception e
                   (throw (if-let [cause (outcome/missing-program
                                          (one-line e) (str "the Go analyzer " (first analyzer))
                                          (str "build it, " (build-command analyzer)
                                               ", and put it on the PATH or name it in :analyzer"))]
                            (outcome/error cause)
                            (ex-info (str "murmuration: the Go analyzer " (first analyzer)
                                          " could not be run: " (one-line e))
                                     {:analyzer analyzer :root (str root)})))))
        {:keys [exit out err]} result]
    (when-not (zero? exit)
      (when-let [cause (analyzer-cause root analyzer (if (str/blank? err) out err))]
        (throw (outcome/error cause)))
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

(defn- under-root? [root-c abs]
  (let [sep java.io.File/separator]
    (or (= abs root-c) (str/starts-with? abs (str root-c sep)))))

(defn- outside-target
  "The first local `target` (resolved against `base`) that lies outside root,
  else nil."
  [root-c base targets]
  (some (fn [t]
          (when (go-modules/local-path? t)
            (let [abs (.getCanonicalPath (go-modules/resolved base t))]
              (when-not (under-root? root-c abs) t))))
        targets))

(defn- local-replace-outside
  "The first `replace ... => <local dir>` target of go.mod under `root` that
  is a local directory outside `root`, else nil. A versioned replace (a module
  path on the right) is not a local directory; a quoted target counts like a
  bare one."
  [root root-c]
  (let [f (io/file root "go.mod")]
    (outside-target root-c root (go-modules/replace-targets (go-modules/lines-of f)))))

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
       (when-let [wf (go-modules/go-work-file root env)]
         (let [wf-c (.getCanonicalPath wf)
               base (.getCanonicalFile (.getParentFile wf))
               base-c (.getCanonicalPath base)
               ls (go-modules/lines-of wf)
               out (outside-target root-c base (concat (go-modules/use-dirs ls) (go-modules/replace-targets ls)))]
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

(defn- ignored-input?
  "Can the build of the module in `root` read the file at `path`, which git
  ignores, as far as its name and place say? A file of the module definition, one
  below vendor/, a .go file that the graph covers, or a native source beside a
  .go file; not one below testdata or a name that begins with a dot or an
  underscore, which go leaves out."
  [root path]
  (boolean
   (or (contains? build-files path)
       (str/starts-with? path "vendor/")
       (and (not-any? #(re-find #"^(?:[._]|testdata$)" %) (str/split path #"/"))
            (or (analysed? root path)
                (and (some #(str/ends-with? path %) native-exts)
                     (not (nested-module? root path))
                     (some #(str/ends-with? % ".go")
                           (.list (.getParentFile (io/file root path))))))))))

(defn- unchanged? [_root _since _settings _path] false)

(defn- state
  "What a go test run depends on beside the files, the tags and the key: the
  flags passed to it and the output of `go version`, asked in `root` because
  the go.mod there may name another toolchain. A go version that cannot be
  read is an exception with one clear line."
  [root settings]
  (let [failed (fn [text]
                 (throw (if-let [cause (first (go-cause/causes root text))]
                          (outcome/error cause)
                          (ex-info (str "murmuration: go version failed: "
                                        (str/trim (str/replace (str text) #"\s+" " ")))
                                   {:root (str root)}))))
        {:keys [exit out err]} (try (shell/sh "go" "version" :dir (str root))
                                    (catch java.io.IOException e (failed (one-line e))))]
    (when-not (and (zero? exit) (not (str/blank? out)))
      (failed err))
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

(def adapter
  "The Go project adapter murmuration.run calls. :analysed? is a path the
  graph of revision `root` covers: a .go file outside vendor and outside any
  nested module (a directory below root with its own go.mod). :build-input?
  answers [root path] and is true for a path the Go build reads itself, which
  is never made known by a file subject. :test-parts answers the test subject's
  package and test name from the subject itself. :only-compiled? is true for an
  example without an Output comment. :compile says whether the whole module
  compiles. :state is what a green run records beside the tree, the tags and
  the key, so Go runs are remembered. :ignored-input? is true for a file that
  counts when git ignores it, beside those the graph names. :preflight answers
  the cause that is sure to keep the tests from running, or nil."
  {:language language
   :settings settings
   :dirs dirs
   :prepare prepare
   :analyze analyze
   :source? source?
   :analysed? (fn [root path] (analysed? root path))
   :build-input? (fn [root path] (build-input? root path))
   :outside-build? (fn [root] (outside-build? root))
   :ignored-input? (fn [root _settings path] (ignored-input? root path))
   :unchanged? unchanged?
   :state state
   :test-name test-name
   :test-parts (fn [s] [(package-of (str (or (:module s) ""))) (str (:name s))])
   :only-compiled? (comp boolean :compiled-only?)
   :preflight build/without-cgo
   :compile build/compile-module
   :run-tests runner/run-tests})
