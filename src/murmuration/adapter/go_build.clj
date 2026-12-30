(ns murmuration.adapter.go-build
  "The build that the flags of go test ask for: which flags are refused because
  the analyzer would see another build, which build tags they set, and whether
  the whole module compiles."
  (:require [clojure.java.shell :as shell]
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

(defn compile-module
  "Does every package of the module in `root` compile, those without a selected
  test too? {:ok? bool :outcome keyword}: :failed when one does not, :not-run
  when go says that something it needs is missing. go list -export compiles them
  with the tags and the build flags of go test and writes no file. It links
  nothing, as go test links no main package: a plugin without a func main, or a
  library that is missing only for the program, is no error here. When it fails
  its errors are printed, and one line names the packages."
  [{:keys [root settings]}]
  (let [argv (concat ["go" "list" "-buildvcs=false" "-export"] (tag-args (:tags settings))
                     (build-args (:go-flags settings)) ["-f" "{{\"\"}}" "./..."])
        {:keys [exit out err]} (try (apply shell/sh (concat argv [:dir (str root)]))
                                    (catch java.io.IOException e
                                      {:exit 1 :err (str (one-line e) "\n")}))
        ok? (= 0 exit)
        ;; what goes to stdout is an empty line for each package
        text (str (when-not (str/blank? out) out) err)
        {:keys [causes broken?]} (when-not ok? (go-cause/findings root text))
        failed? (or broken? (empty? causes))]
    (when-not ok?
      (let [packages (distinct (remove #{"runtime/cgo"} (map second (re-seq #"(?m)^# ([^\s\[]+)" text))))
            what (if failed? "another package could not be compiled" "the module could not be compiled")]
        (binding [*out* *err*]
          (print text)
          (when failed?
            (println (str "murmuration: the module does not compile"
                          (when (seq packages) (str ": " (str/join ", " packages))))))
          (run! println (outcome/lines (map #(assoc % :what what) causes)))
          (flush))))
    {:ok? ok? :outcome (cond ok? :green failed? :failed :else :not-run)}))
