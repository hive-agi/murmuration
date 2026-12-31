(ns murmuration.adapter.go-cause
  "What the go command says when something it needs is missing or does not fit,
  read into the causes of murmuration.outcome. Only messages listed here are
  read; any other one is not guessed."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [murmuration.adapter.go-modules :as go-modules]
            [murmuration.outcome :as outcome]))

(defn- environment
  "The environment the programs get: a variable's value by its name."
  [nm]
  (let [env (if (map? shell/*sh-env*) shell/*sh-env* (System/getenv))]
    (or (get env nm)
        (some (fn [[k v]] (when (.equalsIgnoreCase ^String nm (str k)) v)) env))))

(defn- on-path?
  "Is the program of the command `command` there? A quoted command is not taken
  apart, and counts as there."
  [command]
  (let [program (first (str/split (str/trim (str command)) #"\s+"))
        there? (fn [dir nm] (some #(.isFile (java.io.File. (str dir) (str nm %))) ["" ".exe"]))]
    (cond
      (or (str/blank? program) (re-find #"[\"']" command)) true
      (re-find #"[/\\]" program) (boolean (some #(.isFile (io/file (str program %))) ["" ".exe"]))
      :else (boolean (some #(there? % program)
                           (remove str/blank?
                                   (str/split (str (environment "PATH"))
                                              (re-pattern java.io.File/pathSeparator))))))))

(defn- cgo-settings
  "What go says about cgo in `root`: {:cgo \"0\"|\"1\" :cc command :goos name}."
  [root]
  (let [{:keys [exit out]} (try (shell/sh "go" "env" "CGO_ENABLED" "CC" "GOOS" :dir (str root))
                                (catch java.io.IOException _ nil))]
    (when (= 0 exit)
      (zipmap [:cgo :cc :goos] (map str/trim (str/split-lines out))))))

(defn- no-cgo
  "The cause when go builds without cgo and `flag` needs it. go switches cgo off
  by itself when it finds no C compiler."
  [{:keys [cc]} flag said]
  (if (on-path? cc)
    {:category :program-unfit
     :missing (str "go builds without cgo, which " flag " needs")
     :todo "set CGO_ENABLED=1 in the environment or with go env -w"
     :said said}
    {:category :program-missing
     :missing (str "the C compiler " cc ", which " flag " needs")
     :todo "install a C compiler, or name the one you have in CC"
     :said said}))

(defn without-cgo
  "The cause when go is sure to refuse `flags`, those of -race, -msan and -asan
  that are set, because it builds without cgo; else nil. Asks go once, and not at
  all without such a flag."
  [root flags]
  (when (seq flags)
    (let [{:keys [cgo cc goos] :as found} (cgo-settings root)
          ;; on macOS -race works without cgo
          flag (first (if (= "darwin" goos) (remove #{"-race"} flags) flags))]
      (when (and flag (= "0" cgo))
        (no-cgo found flag (str "go env: CGO_ENABLED=" cgo " CC=" cc))))))

(def ^:private position #"^(\S+\.go):(\d+)(?::\d+)?: ")

(defn- import-at
  "The import path on the line of the file that `line` begins with, or nil."
  [root line]
  (when-let [[_ path n] (re-find position line)]
    (let [f (java.io.File. (str root) ^String path)]
      (when (.isFile f)
        (some->> (nth (str/split-lines (slurp f)) (dec (parse-long n)) nil)
                 (re-find #"\"([^\"]+)\"")
                 second)))))

(defn- own-package?
  "Does the import path `path` belong to a module of the project itself? Then it
  is no dependency."
  [root path]
  (go-modules/own-package? root {"GOWORK" (environment "GOWORK")} path))

(defn- misspelt-standard?
  "Is `path` no package that can be fetched: no dot in its first part, and no
  module of go.mod that can hold it? Go itself has no such package either."
  [root path]
  (boolean (and path (re-find #"^[^./]+(?:/|$)" path) (not (go-modules/required? root path)))))

(def ^:private fetch
  "run go mod download where the module can be reached (see GOPROXY), or keep it in vendor with go mod vendor")

(defn- dependency [missing todo]
  {:category :dependency-missing :missing missing :todo todo})

(defn- no-program [program]
  {:category :program-missing
   :missing program
   :todo (str "install " program " and put it on the PATH")})

(defn- newer-go [asked by]
  {:category :program-unfit
   :missing (str "go is older than the " asked " that " by " asks for")
   :todo (str "install " asked " or later, or let go fetch it with GOTOOLCHAIN=auto and a GOPROXY that has it")})

(defn- missing-package
  "The cause when no module holds the package `path`."
  [root path]
  (cond
    (own-package? root path) ::own

    (not (go-modules/vendored? root))
    (dependency (str "no module of go.mod has the package " path) (str "run go get " path))

    :else
    (dependency (str "vendor does not hold the package " path)
                (if (go-modules/required? root path)
                  "run go mod vendor"
                  (str "run go get " path " and go mod vendor")))))

(def ^:private go-rules
  "What go says of itself, never behind a position in the source: [pattern,
  function of the root, the line and the groups to a cause]. The patterns are
  matched after a leading \"go: \"."
  [[#"^cgo: C compiler \"([^\"]+)\" not found"
    (fn [_ _ cc] {:category :program-missing
                  :missing (str "the C compiler " cc ", which cgo needs")
                  :todo "install a C compiler, or name the one you have in CC"})]
   [#"^(-race|-msan|-asan) requires cgo"
    (fn [root line flag] (no-cgo (cgo-settings root) flag line))]
   [#"^(?:go command required, not found: )?exec: \"([^\"]+)\": executable file not found in "
    (fn [_ _ program] (no-program program))]
   [#"^download go(\d\S*) for \S+: "
    (fn [_ _ version] (newer-go (str "go " version) "go.mod"))]
   [#"^inconsistent vendoring in "
    (fn [_ _] (dependency "vendor does not hold what go.mod requires" "run go mod vendor"))]])

(def ^:private module-rules
  "What go says of a module, by itself or right behind the position of an import:
  as in `go-rules`, matched after a leading \"go: \" or position. The cause is
  ::own for a package of the project itself."
  [[#"^[^\s\"]+@\S+: [^\"]*exec: \"([^\"]+)\": executable file not found in "
    (fn [_ _ program] (no-program program))]
   [#"^(?:module )?([^\s\"]+) requires go >= (\S+) \(running go "
    (fn [_ _ by version] (newer-go (str "go " version) by))]
   [#"^[^\s\"]+@\S+: replacement directory (\S+) does not exist"
    (fn [_ _ dir] (dependency (str "the directory " dir " of a replace in go.mod")
                              "put the directory there, or change the replace"))]
   [#"^(?:[^\s\"]+@\S+: )?missing go\.sum entry (?:for|needed) .*?(?:package |go\.mod file)([^\s;]*)"
    (fn [root line path] (dependency (str "go.sum has no entry for "
                                          (or (not-empty path) (import-at root line) "a module of go.mod"))
                                     "run go mod tidy"))]
   [#"^(?:no required module provides|cannot find module providing) package ([^\s;:]+)"
    (fn [root _ path] (missing-package root path))]
   [#"^(?:[^\s\"]+@\S+: )?module lookup disabled by GOPROXY=off"
    (fn [root line]
      (let [path (import-at root line)]
        (if (or (own-package? root path) (misspelt-standard? root path))
          ::own
          (dependency (str "the module of " (or path "a package in go.mod")) fetch))))]
   [#"^(?:([^\s\"]+)@v\S+: )?(?:invalid version: |reading (\S+)/go\.mod at revision \S+: )?git [^\"]*: exit status 128\b"
    (fn [_ _ module of-file]
      (dependency (str "the module " (or of-file module "of a package in go.mod"))
                  "give git access to its repository (see GOPRIVATE for a private one), or keep it in vendor with go mod vendor"))]
   [#"^([^\s\"]+@v\S+): (?:Get \"|reading https?:)"
    (fn [_ _ module] (dependency (str "the module " module) fetch))]
   [#"^(?:[^\s\"]+@\S+: )?unrecognized import path \"([^\"]+)\": https fetch"
    (fn [_ _ path] (dependency (str "the module of " path) fetch))]])

(def ^:private analyzer-words
  "What the analyzer puts before what go said."
  #"^murmuration-go: (?:err: .*?stderr: (?=\S)|err: |cannot load the package in .*?: )?")

(defn- cause-of-line
  "The cause that `line`, without the words of the analyzer, names: nil when it
  names none, or ::own."
  [root line]
  (let [placed? (re-find position line)
        message (str/replace line (if placed? position #"^go: ") "")]
    (some (fn [[pattern make]]
            (when-let [found (re-find pattern message)]
              (let [cause (apply make root line (when (vector? found) (rest found)))]
                (cond-> cause (map? cause) (assoc :said line)))))
          (if placed? module-rules (concat go-rules module-rules)))))

(defn- source-error?
  "Is `line`, which names no missing thing, an error in the source by itself?"
  [line]
  (boolean (or (re-find position line)
               (re-find #"(?:^|: )build constraints exclude all Go files in " line))))

(defn- broken-block?
  "Do the lines `found`, [line cause] from below one \"# <package>\" on, begin
  with what a compiler, an assembler or a linker says of an error? What go says
  of other packages may follow. A block of warnings only is no error."
  [found]
  (let [said (map first (take-while (comp nil? second)
                                    (remove (fn [[line cause]] (and (nil? cause) (str/starts-with? line "go: "))) found)))]
    (boolean (and (seq said)
                  (not (and (some #(re-find #": (?:warning|note): " %) said)
                            (not-any? #(re-find #"(?i)\berror\b" %) said)))))))

(defn package-header?
  "Is `line` the \"# <package>\" that go puts above what the build of a package
  said? A command that it repeats there also begins with \"# \"."
  [line]
  (boolean (re-find #"^# \S+(?: \[\S+\])?$" line)))

(defn findings
  "What `text`, printed by the go command or the analyzer in `root`, says:
  {:causes [cause] :broken? bool}, the missing things it names, and whether the
  project itself does not compile."
  [root text]
  (let [found (for [line (map #(str/replace % analyzer-words "") (str/split-lines (str text)))
                    :when (not (str/blank? line))]
                [line (or (cause-of-line root line) (outcome/missing-program line))])
        blocks (rest (reduce (fn [blocks entry]
                               (if (package-header? (first entry)) (conj blocks []) (conj (pop blocks) (conj (peek blocks) entry))))
                             [[]] found))]
    {:causes (vec (distinct (filter map? (map second found))))
     :broken? (boolean (or (some (fn [[line cause]] (or (= ::own cause) (and (nil? cause) (source-error? line)))) found)
                           (some broken-block? blocks)))}))

(defn causes
  "The causes that `text`, what the go command or the analyzer printed in
  `root`, names; empty when it holds none, or when it also holds an error in the
  source: then the project does not compile, whatever else is missing."
  [root text]
  (let [{:keys [causes broken?]} (findings root text)]
    (if broken? [] causes)))
