(ns murmuration.adapter.go-build
  "The build that the flags of go test ask for: which flags are refused because
  the analyzer would see another build, which build tags they set, and whether
  the whole module compiles."
  (:require [cheshire.core :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [murmuration.adapter.go-cause :as go-cause]
            [murmuration.outcome :as outcome]))

(defn one-line
  "The message of an exception on one line."
  [t]
  (-> (or (ex-message t) (str t))
      (str/replace #"\s+" " ")
      str/trim))

(def ^:private valued
  "The build flags that take a value, which may itself begin with a dash."
  #{"p" "asmflags" "buildmode" "gccgoflags" "gcflags" "installsuffix" "ldflags" "pgo" "pkgdir" "toolexec"})

(defn- parse
  "The go flags as {:name :words}, up to -args: what follows goes to the test
  binary. `:words` holds the flag and, when its value stands apart, the value."
  [flags]
  (loop [[flag & more] (take-while #(not (contains? #{"-args" "--args"} %)) flags) found []]
    (if (nil? flag)
      found
      (if-let [[_ nm value] (re-matches #"(?s)--?([^-=][^=]*)(?:=(.*))?" flag)]
        (let [apart (when (and (nil? value) (seq more)
                               (or (valued nm) (not (str/starts-with? (first more) "-"))))
                      (first more))]
          (recur (if (and apart (valued nm)) (rest more) more)
                 (conj found {:name nm :words (if apart [flag apart] [flag])})))
        (recur more found)))))

(def ^:private refused
  "Flags that cannot stand in :go-flags, with what to do instead."
  (let [both "set it in GOFLAGS, which the analyzer reads too"]
    {"tags" "name the build tags in :tags"
     "mod" both
     "modfile" both
     "compiler" both
     "overlay" "the analyzer reads the files themselves"
     "coverprofile" "go test may be called more than once, and each call would overwrite the file"}))

(defn check-flags
  "`flags`, or an exception with one line when one of them cannot be used."
  [flags]
  (doseq [{nm :name} (parse flags)
          :let [reason (get refused nm)]
          :when reason]
    (throw (ex-info (str "murmuration: -" nm " cannot stand in :go-flags of murmuration.edn: " reason)
                    {:flag nm})))
  flags)

(defn- on? [flags nm]
  (when-let [{:keys [words]} (last (filter #(= nm (:name %)) (parse flags)))]
    (not (re-find #"=(0|f|F|false|FALSE|False)$" (first words)))))

(def ^:private one-package-flags
  "Flags that go test refuses when it is given more than one package."
  #{"blockprofile" "cpuprofile" "memprofile" "mutexprofile" "trace" "fuzz" "o"})

(defn for-one-package?
  "Do `flags` hold one that go test takes for a single package only?"
  [flags]
  (boolean (some (fn [{nm :name}]
                   (one-package-flags (if (str/starts-with? nm "test.") (subs nm 5) nm)))
                 (parse flags))))

(defn without-cgo
  "The cause when go is sure to refuse a flag of :go-flags for want of cgo, or
  nil. Asks go once, and only when -race, -msan or -asan is set."
  [{:keys [root settings]}]
  (go-cause/without-cgo root (for [nm ["race" "msan" "asan"]
                                   :when (on? (:go-flags settings) nm)]
                               (str "-" nm))))

(defn- environment-tags
  "The build tags of GOFLAGS, from the environment or `go env -w`."
  [root]
  (let [{:keys [exit out]} (try (shell/sh "go" "env" "GOFLAGS" :dir (str root))
                                (catch java.io.IOException _ nil))]
    (when (= 0 exit)
      (some->> (re-seq #"(?:^|\s)'?--?tags=([^\s']*)" out) last second
               (#(str/split % #",")) (remove str/blank?)))))

(defn analyzer-tags
  "The build tags the analyzer needs to see the build of go test: :tags, and the
  tag that -race, -msan or -asan sets. A tag given to the analyzer hides those
  of GOFLAGS, which go test still sees, so they are named with it."
  [root {:keys [tags go-flags]}]
  (if-let [set-by-flag (seq (filter #(on? go-flags %) ["race" "msan" "asan"]))]
    (vec (distinct (concat (if (seq tags) tags (environment-tags root)) set-by-flag)))
    (vec tags)))

(defn tag-args
  "The -tags argument, none when there are no tags: an empty one would hide the
  tags of GOFLAGS."
  [tags]
  (when (seq tags) ["-tags" (str/join "," tags)]))

(def ^:private switches #{"race" "msan" "asan" "trimpath" "linkshared" "modcacherw"})

(defn- build-args [flags]
  (mapcat (fn [{:keys [name words]}]
            (cond (switches name) (take 1 words)
                  (valued name) words))
          (parse flags)))

(def windows? (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- go!
  "Run a go command: {:exit :out :err}, also when go cannot be started."
  [& args]
  (try (apply shell/sh args)
       (catch java.io.IOException e
         {:exit 1 :out "" :err (str (one-line e) "\n")})))

(defn- vet-flag
  "The words of the last -vet of `flags`, or nil."
  [flags]
  (:words (last (filter #(= "vet" (:name %)) (parse flags)))))

(def ^:private build-flags
  "The flags of GOFLAGS that the vet step keeps: those that choose what is built.
  Any other may write a file, change the source or choose another checker."
  (into #{"tags" "mod" "modfile" "overlay" "compiler" "buildvcs"} (concat valued switches)))

(defn- goflags-words
  "The flags of `text`, a value of GOFLAGS, as {:name :word :written}. A word may
  stand in quotes, which hold no escapes; `:written` keeps them."
  [text]
  (for [written (re-seq #"'[^']*'|\"[^\"]*\"|[^ \t\n\r]+" text)
        :let [word (if (re-find #"^['\"]" written) (subs written 1 (dec (count written))) written)]]
    {:name (second (re-find #"^--?([^-=][^=]*)" word)) :word word :written written}))

(defn- environment-with
  "The environment of the programs that are started, with GOFLAGS set to the
  words `written`. go reads an empty GOFLAGS from its settings file, so no words
  are a blank."
  [written]
  (assoc (into {} (if (map? shell/*sh-env*) shell/*sh-env* (System/getenv)))
         "GOFLAGS" (if (seq written) (str/join " " written) " ")))

(defn vet-checks
  "The flags of the vet checks that go test runs in `root` with `flag`, its -vet
  or nil, as the go in use names them: go test -n prints the vet command and runs
  nothing. Commands for packages of the standard library may stand before it.
  Empty when vet runs all its checks, nil when the command cannot be read."
  [root flag env]
  (let [file (java.io.File/createTempFile "murmuration" ".go")]
    (try
      (spit file "package p\n")
      (let [{:keys [exit err]} (apply go! (concat ["go" "test" "-n"] flag [(str file) :dir (str root) :env env]))
            [_ flags] (when (= 0 exit)
                        (last (re-seq #"(?m)[/\\]vet(?:\.exe)?\"?((?: -\S+)*) \"?\$WORK\S*vet\.cfg\"?\r?$" err)))]
        (when flags
          (vec (remove str/blank? (str/split flags #" ")))))
      (finally (.delete file)))))

(defn- vet-by-building
  "The answer of a go test that builds every test binary, which vets, keeps none
  and runs none. A go before 1.21 cannot do that for several packages."
  [args]
  (let [{:keys [err] :as answer} (apply go! (concat ["go" "test" "-c" "-o" (if windows? "NUL" "/dev/null")] args))
        said "cannot use -c flag with multiple packages"]
    (cond-> answer
      (str/includes? (str err) said)
      (assoc :causes [{:category :program-unfit
                       :missing "go is older than the go 1.21 that vets a module whose checks cannot be read"
                       :todo "install go 1.21 or later, or put -vet=off in :go-flags and run go vet yourself"
                       :said said}]))))

(defn- goflags
  "GOFLAGS as go reads it in `root`, from the environment or a settings file:
  {:goflags text}, or the answer of go when it cannot be read. As JSON, since
  flags in GOFLAGS itself change the printed form."
  [root]
  (let [{:keys [exit out] :as answer} (go! "go" "env" "-json=true" "-u=false" "-w=false" "GOFLAGS" :dir (str root))
        text (when (= 0 exit)
               (try (get (json/parse-string out) "GOFLAGS")
                    (catch com.fasterxml.jackson.core.JsonProcessingException _ nil)))]
    (if (string? text)
      {:goflags text}
      (assoc answer :exit 1 :sentence "murmuration: go env GOFLAGS failed, so the vet checks did not run"))))

(defn- vet-module
  "Run over the whole module the vet checks that go test runs on a package: the
  answer of go, or nil with -vet=off. The last -vet of :go-flags counts, else
  that of GOFLAGS, whose build flags alone reach these commands. When the checks
  cannot be read, go test itself vets."
  [{:keys [root settings]}]
  (let [{:keys [tags go-flags]} settings
        {text :goflags :as asked} (goflags root)]
    (if-not text
      asked
      (let [words (goflags-words text)
            flag (or (vet-flag go-flags)
                     (some-> (last (filter #(= "vet" (:name %)) words)) :word vector))
            env (environment-with (map :written (filter (comp build-flags :name) words)))
            build (concat ["-buildvcs=false"] (tag-args tags) (build-args go-flags))
            in-module ["./..." :dir (str root) :env env]]
        (when-not (re-find #"(?:=|^)off$" (str (last flag)))
          (if-let [checks (vet-checks root flag env)]
            (apply go! (concat ["go" "vet"] build checks in-module))
            (vet-by-building (concat build flag in-module))))))))

(defn- judge
  "The outcome of a go command over the whole module, from its answer. When it
  failed, what go says is printed, and then the causes, begun with `what`, or
  the line that `sentence` makes of the text. An answer may bring its own
  `:causes`."
  [root {:keys [exit out err] known :causes} what sentence]
  (let [ok? (= 0 exit)
        ;; go list writes an empty line to stdout for each package
        text (str (when-not (str/blank? out) out) err)
        causes (when-not ok? (or known (go-cause/causes root text)))]
    (when-not ok?
      (binding [*out* *err*]
        (print text)
        (if (seq causes)
          (run! println (outcome/lines (map #(assoc % :what what) causes)))
          (println (sentence text)))
        (flush)))
    {:ok? ok? :outcome (cond ok? :green (seq causes) :not-run :else :failed)}))

(defn compile-module
  "Does every package of the module in `root` compile and pass the vet checks of
  go test, those without a selected test too? {:ok? bool :outcome keyword}:
  :failed when one does not, :not-run when go says that something it needs is
  missing. go list -export compiles them with the tags and the build flags of go
  test and writes no file. It links nothing, as go test links no main package: a
  plugin without a func main, or a library that is missing only for the program,
  is no error here. When a step fails its errors are printed; one line names the
  packages that do not compile."
  [{:keys [root settings] :as seam}]
  (let [compiled (judge root
                        (apply go! (concat ["go" "list" "-buildvcs=false" "-export"] (tag-args (:tags settings))
                                           (build-args (:go-flags settings))
                                           ["-f" "{{\"\"}}" "./..." :dir (str root)]))
                        "the module could not be compiled"
                        (fn [text]
                          (let [packages (distinct (map second (re-seq #"(?m)^# ([^\s\[]+)" text)))]
                            (str "murmuration: the module does not compile"
                                 (when (seq packages) (str ": " (str/join ", " packages)))))))
        vetted (when (:ok? compiled) (vet-module seam))]
    (if vetted
      (judge root vetted "go vet could not check the module"
             (constantly (or (:sentence vetted)
                             "murmuration: the vet checks that go test runs do not pass")))
      compiled)))
