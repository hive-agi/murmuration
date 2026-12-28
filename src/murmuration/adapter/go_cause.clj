(ns murmuration.adapter.go-cause
  "What the go command says when something it needs is missing or does not fit,
  read into the causes of murmuration.outcome. Only messages listed here are
  read; any other one is not guessed."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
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
  "Does the import path `path` belong to the module in `root` itself? Then it is
  no dependency."
  [root path]
  (let [f (io/file root "go.mod")
        module (when (.isFile f)
                 (second (re-find #"(?m)^\s*module\s+\"?([^\s\"]+)" (slurp f))))]
    (boolean (and module path
                  (or (= path module) (str/starts-with? path (str module "/")))))))

(def ^:private fetch
  "run go mod download where the module can be reached (see GOPROXY), or keep it in vendor with go mod vendor")

(defn- dependency [missing todo]
  {:category :dependency-missing :missing missing :todo todo})

(defn- newer-go [asked by]
  {:category :program-unfit
   :missing (str "go is older than the " asked " that " by " asks for")
   :todo (str "install " asked " or later, or let go fetch it with GOTOOLCHAIN=auto and a GOPROXY that has it")})

(def ^:private rules
  "[pattern, function of the root, the line and the groups to a cause or nil]."
  [[#"cgo: C compiler \"([^\"]+)\" not found"
    (fn [_ _ cc] {:category :program-missing
                  :missing (str "the C compiler " cc ", which cgo needs")
                  :todo "install a C compiler, or name the one you have in CC"})]
   [#"go: (-race|-msan|-asan) requires cgo"
    (fn [root line flag] (no-cgo (cgo-settings root) flag line))]
   [#"exec: \"([^\"]+)\": executable file not found in "
    (fn [_ _ program] {:category :program-missing
                       :missing program
                       :todo (str "install " program " and put it on the PATH")})]
   [#"(\S+) requires go >= (\S+) \(running go "
    (fn [_ _ by version] (newer-go (str "go " version) by))]
   [#"go: download go(\d\S*) for \S+: "
    (fn [_ _ version] (newer-go (str "go " version) "go.mod"))]
   [#"inconsistent vendoring in "
    (fn [_ _] (dependency "vendor does not hold what go.mod requires" "run go mod vendor"))]
   [#"replacement directory (\S+) does not exist"
    (fn [_ _ dir] (dependency (str "the directory " dir " of a replace in go.mod")
                              "put the directory there, or change the replace"))]
   [#"missing go\.sum entry for .*?(?:package |go\.mod file)([^\s;]*)"
    (fn [root line path] (dependency (str "go.sum has no entry for "
                                          (or (not-empty path) (import-at root line) "a module of go.mod"))
                                     "run go mod tidy"))]
   [#"(?:no required module provides|cannot find module providing) package ([^\s;:]+)"
    (fn [root _ path] (when-not (own-package? root path)
                        (dependency (str "no module of go.mod has the package " path)
                                    (str "run go get " path))))]
   [#"module lookup disabled by GOPROXY=off"
    (fn [root line] (dependency (str "the module of " (or (import-at root line) "a package in go.mod")) fetch))]
   [#"(\S+@v\S+): (?:Get \"|reading https?:)"
    (fn [_ _ module] (dependency (str "the module " module) fetch))]
   [#"unrecognized import path \"([^\"]+)\": https fetch"
    (fn [_ _ path] (dependency (str "the module of " path) fetch))]])

(defn- cause-of-line [root line]
  (some (fn [[pattern make]]
          (when-let [found (re-find pattern line)]
            (when-let [cause (apply make root line (when (vector? found) (rest found)))]
              ;; the analyzer hands on what go said behind a text of its own
              (assoc cause :said (str/replace line #"^murmuration-go: err: .*?stderr: (?=\S)" "")))))
        rules))

(defn causes
  "The causes that `text`, what the go command or the analyzer printed in
  `root`, names; empty when it holds none, or when it also holds an error in the
  source: then the project does not compile, whatever else is missing."
  [root text]
  (let [found (for [line (str/split-lines (str text))
                    :when (not (str/blank? line))]
                [line (or (cause-of-line root line) (outcome/missing-program line))])]
    (if (some (fn [[line cause]] (and (nil? cause) (re-find position line))) found)
      []
      (vec (distinct (keep second found))))))
