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
            [clojure.string :as str])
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
  Jars are unpacked below `dir`."
  [entries dir]
  (let [found (into [] (comp (map-indexed (fn [i entry] (exports-of entry (io/file dir (str i)))))
                             cat)
                    entries)
        good (remove :broken found)]
    (assoc (first-wins good)
           :classpath (mapv :dir good)
           :broken (vec (keep :broken found)))))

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
          (cons config (concat (vals (:config-in-ns config))
                               (vals (:config-in-call config)))))))

(defn under
  "The part of `exports` that `config`, a project's resolved config, leaves
  open. The project wins macro by macro: an exported hook goes also when the
  project has only a :lint-as for its macro."
  [exports config]
  (let [own (configured config)]
    (reduce (fn [m k] (update m k #(apply dissoc % own))) exports kinds)))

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

(defn- known-places
  "Where a reading says what a name is: a definition, a local, the use of a
  local, or a var of a known namespace."
  [{:keys [analysis]}]
  (into #{} (map name-place)
        (concat (:var-definitions analysis) (:locals analysis) (:local-usages analysis)
                (remove unknown? (:var-usages analysis)))))

(defn- and-more
  "`xs`, and those of `ys` whose key no x has."
  [key-of xs ys]
  (let [seen (into #{} (map key-of) xs)]
    (into (vec xs) (remove (comp seen key-of)) ys)))

(defn explain
  "Two readings of the same files by clj-kondo, `plain` without the exports and
  `with` them (its :locals analysed), as one. An export may be wrong, and a hook
  is free to drop a form, so the second reading only adds: definitions and
  usages. An unresolved name of the first goes in one case only, when the second
  does not report it and says what stands there.
  A definition that only the second one has carries :exported? true: its macro
  may do more on loading than define a name."
  [plain with]
  (let [known (known-places with)
        var-key (juxt :filename :ns :name)
        still (into #{} (comp (filter (comp unresolved :type)) (map place)) (:findings with))
        explained? (fn [p] (and (contains? known p) (not (contains? still p))))
        parts [:var-definitions :var-usages]
        a (:analysis plain)
        b (dissoc (:analysis with) :locals :local-usages)]
    {:findings (vec (remove #(and (unresolved (:type %)) (explained? (place %)))
                            (:findings plain)))
     :analysis
     (assoc (merge-with (partial and-more identity)
                        (apply dissoc a parts) (apply dissoc b parts))
            :var-definitions (and-more var-key (:var-definitions a)
                                       (map #(assoc % :exported? true) (:var-definitions b)))
            :var-usages (and-more (juxt name-place :to :name (comp boolean :defmethod))
                                  (remove #(and (unknown? %) (explained? (name-place %)))
                                          (:var-usages a))
                                  (:var-usages b)))}))

(defn failures
  "What the hooks of the second reading said when they failed, as text."
  [plain with]
  (let [messages (fn [r] (into #{} (comp (filter #(= :hook (:type %)))
                                         (map #(str/replace (str (:message %)) #"\s+" " ")))
                               (:findings r)))]
    (sort (remove (messages plain) (messages with)))))
