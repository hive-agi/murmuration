(ns murmuration.adapter.last-run
  "The last green run of a language adapter that remembers its runs: what is
  recorded, whether it speaks about this project, and what differs from now.

  An adapter remembers its runs when it has :state, a function of the project
  directory and its settings that answers a map of what a test run depends on
  beside the files. The record is the one of murmuration.adapter.baseline,
  marked with the adapter's :language."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.git :as git]))

(defn recorded
  "The recorded baseline of `root`: {:baseline state-or-nil :error nil} or,
  when a baseline file is there and cannot be read or does not load, {:baseline
  nil :error one-line-reason}. A missing file is simply no baseline, and so is
  a file that holds only other project directories of the repository."
  [root]
  (try
    (let [f (baseline/record-file root)
          data (when (.isFile f)
                 (try
                   (edn/read-string (slurp f))
                   (catch Exception e
                     (throw (ex-info (str "the baseline file " (.getPath f) " cannot be read: "
                                          (or (ex-message e) (str e)))
                                     {})))))]
      (if (or (not (.isFile f))
              (and (map? data) (not (contains? data (baseline/project-key root)))))
        {:baseline nil :error nil}
        (if-let [loaded (baseline/load root)]
          {:baseline loaded :error nil}
          {:baseline nil
           :error (str "the baseline file " (.getPath f) " is there but does not load: its tree is no longer in the repository or its entry is not a state")})))
    (catch Exception e
      {:baseline nil :error (str/replace (or (ex-message e) (str e)) #"\s+" " ")})))

(defn own
  "`baseline` when a run of `adapter` recorded it, else nil: a run of another
  language's tests says nothing about these."
  [adapter baseline]
  (when (and (:state adapter) (:language adapter)
             (= (:language adapter) (:language baseline)))
    baseline))

(defn state
  "What a green run of `adapter` in `root` would record now, the key excepted.
  Computed before the tests run, so a file saved meanwhile is not taken as
  tested."
  [root adapter settings]
  (merge (select-keys (baseline/state root settings []) [:tree :tags :links :murmuration])
         {:language (:language adapter)}
         ((:state adapter) root settings)))

(defn- difference
  "What differs between two values of the state key `k`, as short texts."
  [k was now]
  (cond
    (= k :links) ["a nested repository or the target of a symbolic link"]

    (and (sequential? was) (sequential? now))
    (let [one (str/replace (name k) #"s$" "")
          texts (concat (map #(str "+" one " " %) (remove (set was) now))
                        (map #(str "-" one " " %) (remove (set now) was)))]
      (if (seq texts) (vec (sort (distinct texts))) ["another order"]))

    :else [(str (or was "unknown") " -> " (or now "unknown"))]))

(defn differences
  "What the recorded state `was` and the state `now` disagree on, for the keys
  of `now` that `plan` does not compare itself (it compares the tree, the tags
  and the key): {:reason text :because [texts]}, or nil when they agree."
  [was now]
  (let [found (for [k (sort (remove #{:tree :tags :key :language} (keys now)))
                    :when (not= (get was k) (get now k))]
                [k (difference k (get was k) (get now k))])]
    (when (seq found)
      {:reason (str/join "; " (for [[k texts] found]
                                (str "the baseline " (str/replace (name k) "-" " ")
                                     " changed: " (str/join ", " texts))))
       :because (vec (mapcat second found))})))

(defn- content-hash
  "A sha-256 of the bytes of the file at `path` below `root`, or nil when there
  is no file that can be read."
  [root path]
  (let [f (io/file root path)]
    (when (.isFile f)
      (try
        (let [digest (java.security.MessageDigest/getInstance "SHA-256")
              buffer (byte-array 65536)]
          (with-open [in (io/input-stream f)]
            (loop []
              (let [n (.read in buffer)]
                (when-not (neg? n)
                  (.update digest buffer 0 n)
                  (recur)))))
          (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest digest))))
        (catch java.io.IOException _unreadable nil)))))

(defn ignored-files
  "The files below `root` that git ignores and for which `counts?` is true, as a
  sorted map of path to content hash. No revision holds them, so a green run
  has to record them: when one is gone, neither graph shows it."
  [root counts?]
  (into (sorted-map)
        (for [path (str/split (git/git root "ls-files" "--others" "--ignored" "--exclude-standard" "-z")
                              #"\u0000")
              :when (and (seq path) (counts? path))
              :let [content (content-hash root path)]
              :when content]
          [path content])))

(defn lost-files
  "The paths on which `was`, what `ignored-files` answered for the last green
  run, and `now`, what it answers now, differ and that the graph of now cannot
  account for: the file is gone, or it is new or changed and `in-graph?` is
  false for it. One that is in the graph is a difference to the old graph, which
  never holds it. Without a list of the last green run, `was` nil, none."
  [root was now in-graph?]
  (when was
    (vec (sort (concat
                (for [[path content] was
                      :let [found (content-hash root path)]
                      :when (or (nil? found)
                                (and (not= content found) (not (in-graph? path))))]
                  path)
                (for [path (keys now)
                      :when (not (or (contains? was path) (in-graph? path)))]
                  path))))))

(defn- ignored-record
  "Where the ignored files of an adapter that does not remember its runs are
  kept, one entry per project directory."
  [root]
  (io/file (.getParentFile (baseline/record-file root)) "ignored.edn"))

(defn kept-ignored
  "What `keep-ignored!` wrote for `root` last, or nil."
  [root]
  (try
    (let [f (ignored-record root)
          found (when (.isFile f) (get (edn/read-string (slurp f)) (baseline/project-key root)))]
      (when (map? found) found))
    (catch Exception _ nil)))

(defn keep-ignored!
  "Keep the ignored files of a green run whose adapter does not remember its
  runs, also when there are none: a later one is new then. A failure is one line
  on stderr."
  [root files]
  (try
    (when (not= files (kept-ignored root))
      (let [f (ignored-record root)
            all (try (when (.isFile f) (edn/read-string (slurp f)))
                     (catch Exception _unreadable nil))]
        (io/make-parents f)
        (spit f (pr-str (assoc (if (map? all) all {}) (baseline/project-key root) (into {} files))))))
    (catch Exception e
      (binding [*out* *err*]
        (println "murmuration: the ignored files of this run could not be recorded:"
                 (str/replace (or (ex-message e) (str e)) #"\s+" " "))))))

(defn record!
  "Record `state` as the last green run in `root`. The tests passed whether or
  not it can be written, so a failure is one line on stderr and the next run
  starts from the older record."
  [root state]
  (try
    (baseline/save! root state)
    (catch Exception e
      (binding [*out* *err*]
        (println "murmuration: the green run could not be recorded:"
                 (str/replace (or (ex-message e) (str e)) #"\s+" " "))))))

(defn record-same!
  "Record `state`, taken before the analysis, with `more`, when the project is
  still in that state. When it is not, the tests may have run on other files
  than the plan was made for, so nothing is recorded and one line on stderr
  says why. Only paths below `root` count, as for the plan, and not those for
  which `apart?` is true: no test depends on them."
  [root adapter settings before more apart?]
  (let [reason (try
                 (let [now (state root adapter settings)
                       paths (remove apart? (git/changed-paths root (:tree before) (:tree now)))]
                   (cond
                     (seq paths) (str "files changed while it ran: " (str/join ", " paths))
                     (not= (dissoc before :tree) (dissoc now :tree))
                     (:reason (differences before now))))
                 (catch Exception e
                   (str "the state after it cannot be read: "
                        (str/replace (or (ex-message e) (str e)) #"\s+" " "))))]
    (if reason
      (binding [*out* *err*]
        (println (str "murmuration: this run is not recorded, " reason)))
      (record! root (merge before more)))))
