(ns murmuration.adapter.kondo-exports
  "The clj-kondo configs that the libraries on a classpath export, under
  clj-kondo.exports/<group>/<artifact>/config.edn with their hooks beside it.

  clj-kondo itself reads them only from a project's .clj-kondo/imports, which a
  fresh clone or an old revision may not have. Here they are read from the
  classpath, and nothing is written into the project.

  Only what says the meaning of a macro is taken: :lint-as, and the
  :analyze-call and :macroexpand hooks. Everything else in an export (linter
  levels, exclusions, ignores, :skip-args, :config-in-call, string hooks) could
  only hide a name, and is left out."
  (:require [clj-kondo.impl.config :as kondo-config]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clj-kondo.impl.hooks :as hooks]
            [sci.ctx-store :as store])
  (:import (java.io File)
           (java.util.zip ZipEntry ZipFile)))

(def ^:private prefixes
  "Where a classpath entry keeps its exports; malli's are one directory down."
  ["clj-kondo.exports/" "clj-kondo/clj-kondo.exports/"])

(defn- export-path
  "[prefix path-below-it] of a path inside an export, or nil."
  [path]
  (some (fn [p] (when (str/starts-with? path p) [p (subs path (count p))])) prefixes))

(defn- config-path?
  "<group>/<artifact>/config.edn, or <name>/config.edn as a few libraries have."
  [path]
  (let [parts (str/split path #"/")]
    (and (= "config.edn" (last parts)) (<= 2 (count parts) 3))))

(defn- unpack-jar!
  "Write the export files of a jar below `dir`. Returns the export roots."
  [file dir]
  (let [base (.normalize (.toPath (.getCanonicalFile (io/file dir))))]
    (with-open [zip (ZipFile. (io/file file))]
      (into #{}
            (for [^ZipEntry e (enumeration-seq (.entries zip))
                  :let [[prefix path] (export-path (.getName e))
                        target (when path (.normalize (.resolve base (str prefix path))))]
                  :when (and path (not (.isDirectory e)) (.startsWith target base))]
              (do (io/make-parents (.toFile target))
                  (with-open [in (.getInputStream zip e)]
                    (io/copy in (.toFile target)))
                  (io/file dir prefix)))))))

(defn- config-files
  "[name config-file] for each export below an export root, sorted."
  [^File root]
  (let [base (.toPath root)]
    (sort-by first
             (for [^File f (file-seq root)
                   :let [path (str/replace (str (.relativize base (.toPath f))) File/separator "/")]
                   :when (and (.isFile f) (config-path? path))]
               [(subs path 0 (str/last-index-of path "/")) f]))))

(defn- read-config [^File f]
  (edn/read-string
   {:readers {'include (fn [path] (read-config (io/file (.getParentFile f) path)))}}
   (slurp f)))

(defn- symbols-only
  "The entries of a config map that lead from a qualified symbol to another.
  Throws when it is not a map."
  [m]
  (when-not (or (nil? m) (map? m))
    (throw (ex-info "not a map" {})))
  (into {} (filter (fn [[k v]] (and (qualified-symbol? k) (qualified-symbol? v)))) m))

(defn- why [e] (str/replace (or (ex-message e) (str (class e))) #"\s+" " "))

(defn unused
  "The line that says that the exports are left out of a reading, and why."
  [reason]
  (str "murmuration: the clj-kondo configs of dependencies are not used, their macros stay unknown: "
       (if (instance? Throwable reason) (why reason) reason)))

(defn- read-export [[export-name ^File f]]
  (try
    (let [config (read-config f)
          _ (when-not (map? config) (throw (ex-info "not a map" {})))
          hooks (:hooks config)]
      (when-not (or (nil? hooks) (map? hooks)) (throw (ex-info ":hooks is not a map" {})))
      {:lint-as (symbols-only (:lint-as config))
       :analyze-call (symbols-only (:analyze-call hooks))
       :macroexpand (symbols-only (:macroexpand hooks))
       :dir (.getParentFile f)})
    (catch Exception e
      {:broken (str export-name " (" (why e) ")")})
    ;; a file that includes itself
    (catch StackOverflowError e
      {:broken (str export-name " (" (why e) ")")})))

(defn- exports-of
  "The exports of one classpath entry. A jar is unpacked below `dir`, because
  clj-kondo loads hooks from files; a directory is read where it is."
  [entry dir]
  (let [f (io/file entry)]
    (try
      (let [roots (cond (.isDirectory f) (map #(io/file f %) prefixes)
                        (.isFile f) (unpack-jar! f dir))]
        (->> roots
             (filter #(.isDirectory ^File %))
             (mapcat config-files)
             (mapv read-export)))
      (catch Exception e
        [{:broken (str (.getName f) " (" (why e) ")")}]))))

(def ^:private kinds [:lint-as :analyze-call :macroexpand])

(defn- first-wins
  "One map of the exports `good`. The first export that says anything about a
  macro says all of it, as clj-kondo asks a hook before it asks :lint-as."
  [good]
  (reduce (fn [acc export]
            (let [said (into #{} (mapcat #(keys (get acc %))) kinds)]
              (reduce (fn [m k] (update m k merge (apply dissoc (get export k) said)))
                      acc kinds)))
          (zipmap kinds (repeat {}))
          good))

(defn from-classpath
  "What the classpath `entries` export, the first entry winning as on a
  classpath:
    :lint-as       macro -> the macro it reads like
    :analyze-call  macro -> hook
    :macroexpand   macro -> hook
    :classpath     directories clj-kondo loads the hooks from
    :broken        what could not be read, as text
    :given-up      an atom: did a hook not end, so that they are not used again?
  Jars are unpacked below `dir`."
  [entries dir]
  (let [found (into [] (comp (map-indexed (fn [i entry] (exports-of entry (io/file dir (str i)))))
                             cat)
                    entries)
        good (remove :broken found)]
    (assoc (first-wins good)
           :classpath (mapv :dir good)
           :broken (vec (keep :broken found))
           :given-up (atom false))))

(defn- all-configs
  "A resolved config and those it has for a namespace or a call."
  [config]
  (cons config (concat (vals (:config-in-ns config)) (vals (:config-in-call config)))))

(defn- configured
  "The macros a resolved config says something about, in a namespace's or a
  call's own config too. What clj-kondo ships does not count."
  [config]
  (let [shipped (:lint-as kondo-config/default-config)]
    (into #{}
          (mapcat (fn [c]
                    (concat (for [[k v] (:lint-as c) :when (not= v (get shipped k))] k)
                            (keys (get-in c [:hooks :analyze-call]))
                            (keys (get-in c [:hooks :macroexpand])))))
          (all-configs config))))

(defn- grouped?
  "Does a namespace group of one of `configs` give `macro` a name that is in
  `own`? A group that goes by file name may hold any namespace. A pattern that
  cannot be read counts as one that matches."
  [configs own macro]
  (boolean
   (some (fn [{:keys [pattern filename-pattern name]}]
           (and (contains? own (symbol (str name) (clojure.core/name macro)))
                (or (some? filename-pattern)
                    (try (re-find (re-pattern pattern) (namespace macro))
                         (catch Exception _ true)))))
         (mapcat :ns-groups configs))))

(defn under
  "The part of `exports` that `config`, a project's resolved config, leaves
  open. The project wins macro by macro, also when it names the macro through one
  of its :ns-groups: an exported hook goes also when the project has only a
  :lint-as for its macro."
  [exports config]
  (let [own (configured config)
        configs (all-configs config)
        open (fn [said] (into {} (remove (fn [[macro _]]
                                           (or (contains? own macro) (grouped? configs own macro))))
                              said))]
    (reduce (fn [m k] (update m k open)) exports kinds)))

(defn uses?
  "Does the reading `plain`, made with `config`, use a macro that `exports`
  explain?"
  [exports config plain]
  (let [macros (into #{} (mapcat #(keys (get exports %))) kinds)]
    (boolean (or (some macros (vals (:lint-as config)))
                 (some #(contains? macros (symbol (str (:to %)) (str (:name %))))
                       (get-in plain [:analysis :var-usages]))))))

(defn add
  "`config` with `exports`, cut to what it leaves open, added."
  [config exports]
  (-> config
      (update :lint-as merge (:lint-as exports))
      (update-in [:hooks :analyze-call] merge (:analyze-call exports))
      (update-in [:hooks :macroexpand] merge (:macroexpand exports))
      (update :classpath (fnil into []) (:classpath exports))))

;; ---------------------------------------------------------------- two readings

(def ^:private unresolved
  #{:unresolved-symbol :unresolved-var :unresolved-namespace})

(defn- place [m] [(:filename m) (:row m) (:col m)])
(defn- name-place [m] [(:filename m) (or (:name-row m) (:row m)) (or (:name-col m) (:col m))])

(defn- unknown? [usage] (= :clj-kondo/unknown-namespace (:to usage)))

(defn- spaces
  "File name -> the set of namespaces a reading finds in it."
  [reading]
  (update-vals (group-by :filename (get-in reading [:analysis :namespace-definitions]))
               #(into #{} (map :name) %)))

(defn- var-key [ns-name var-name] [ns-name (symbol (str var-name))])

(defn- dispatching
  "The names, as `var-key`s, that stand for code in other places: a protocol, its
  methods and a multimethod, told by their definition or by an implementation."
  [readings]
  (let [dispatch? #(contains? #{"defprotocol" "definterface" "defmulti"} (some-> % name))]
    (into #{}
          (mapcat (fn [{:keys [analysis]}]
                    (concat
                     (for [d (:var-definitions analysis)
                           :when (or (:protocol-name d)
                                     (dispatch? (:defined-by d))
                                     (dispatch? (:defined-by->lint-as d)))]
                       (var-key (:ns d) (:name d)))
                     (for [i (:protocol-impls analysis)
                           n [(:protocol-name i) (:method-name i)]
                           :when n]
                       (var-key (:protocol-ns i) n))
                     (for [u (:var-usages analysis) :when (:defmethod u)]
                       (var-key (:to u) (:name u))))))
          readings)))

(defn explain
  "What the reading `with` the exports (its :locals analysed) says beside the
  `plain` one of the same files. An export may be wrong, and a hook may drop,
  rename or move a form, so nothing that the plain reading found is replaced:
    :findings  those of the plain reading, without the unresolved names that the
               other one explains: it does not report the name, and has at the
               same place that name as a definition, a local or a var it knows,
               or a definition whose name begins or ends with it
    :names     #{[namespace name]} that only the exports define
    :analysis  the parts of the other reading that can only add a dependency
  A name that stands for code in other places, such as a protocol, is never
  explained: the plain graph has no edge to that code. A file in which a hook
  makes other namespaces than the text has counts as not read again."
  [plain with]
  (let [plain-spaces (spaces plain)
        with-spaces (spaces with)
        same-spaces? (fn [{:keys [filename]}]
                       (= (get plain-spaces filename) (get with-spaces filename)))
        more (update-vals (:analysis with) #(filterv same-spaces? %))
        elsewhere (dispatching [plain with])
        said (juxt :lang name-place (comp str :name))
        definitions (remove #(contains? elsewhere (var-key (:ns %) (:name %)))
                            (:var-definitions more))
        known (into #{} (map said)
                    (concat definitions (:locals more) (:local-usages more)
                            (remove #(or (unknown? %)
                                         (contains? elsewhere (var-key (:to %) (:name %))))
                                    (:var-usages more))))
        defined-at (group-by (juxt :lang name-place) definitions)
        made-from? (fn [usage]
                     (let [text (str (:name usage))]
                       (some #(or (str/starts-with? (str (:name %)) text)
                                  (str/ends-with? (str (:name %)) text))
                             (get defined-at [(:lang usage) (name-place usage)]))))
        still (into #{} (comp (filter (comp unresolved :type)) (map place)) (:findings with))
        written (group-by name-place (get-in plain [:analysis :var-usages]))
        explained? (fn [p]
                     (let [usages (get written p)]
                       (and (seq usages)
                            (every? #(or (contains? known (said %)) (made-from? %)) usages)
                            (not (contains? still p)))))
        defined (map #(var-key (:ns %) (:name %)) (get-in plain [:analysis :var-definitions]))]
    {:findings (vec (remove #(and (unresolved (:type %)) (explained? (place %)))
                            (:findings plain)))
     :names (into #{}
                  (comp (filter #(contains? (get plain-spaces (:filename %)) (:ns %)))
                        (map #(var-key (:ns %) (:name %)))
                        (remove (into elsewhere defined)))
                  (:var-definitions more))
     :analysis (select-keys more [:var-usages :namespace-usages :protocol-impls
                                  :java-class-usages])}))

(defn failures
  "What the hooks of the second reading said when they failed, as text."
  [plain with]
  (let [messages (fn [r] (into #{} (comp (filter #(= :hook (:type %)))
                                         (map #(str/replace (str (:message %)) #"\s+" " ")))
                               (:findings r)))]
    (sort (remove (messages plain) (messages with)))))

(defn limit-ms
  "How long the reading with exports may take when the plain one took
  `plain-ms`. Reached only by a hook that does not end."
  [plain-ms]
  (max 30000 (* 10 plain-ms)))

(defn reading
  "What `read-files`, a function of a clj-kondo :file-analyzed-fn, answers within
  `ms` milliseconds: {:reading r}, or {:failed reason}. The hooks it runs are
  foreign code: what they print is dropped, and they leave nothing behind in
  clj-kondo's interpreter, which every reading of this JVM shares.
  A reading that takes too long cannot be ended from outside, so its thread
  stops for good at the next step of a hook or at the end of its file."
  [read-files ms]
  (let [late? (atom false)
        answer (promise)
        stop-when-late (fn [& _]
                         (while @late?
                           (try (Thread/sleep Long/MAX_VALUE)
                                (catch InterruptedException _ nil))))
        work (fn []
               (let [nowhere (java.io.Writer/nullWriter)
                     found (try
                             (binding [*out* nowhere *err* nowhere]
                               {:reading (read-files stop-when-late)})
                             (catch Throwable e {:failed (why e)}))]
                 (deliver answer found)))]
    (hooks/reset-ctx!)
    (store/swap-ctx! assoc :interrupt-fn stop-when-late)
    (try
      (doto (Thread. ^Runnable work "murmuration-kondo-exports")
        (.setDaemon true)
        (.start))
      (let [found (deref answer ms nil)]
        (or found
            (do (reset! late? true)
                {:failed (str "a hook did not end within " (quot ms 1000) " s")})))
      (finally
        (hooks/reset-ctx!)))))
