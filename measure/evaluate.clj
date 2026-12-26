(ns evaluate
  "Compare what the selector says with what break_each.clj observed, and walk
  the history of a repository.
    clojure -M:test -m evaluate observed <checkout> <out.edn>
    clojure -M:test -m evaluate history  <checkout> <commits>"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- analyze
  "OUTSIDE in the environment: a directory with the dependencies' source that
  calls back into the project, as murmuration.adapter.classpath exports it."
  [root]
  (clj/analyze {:root root :paths ["src"] :test-paths ["test"]
                :outside (System/getenv "OUTSIDE")}))

(defn- percent [a b] (if (zero? b) 0.0 (/ (Math/round (* 1000.0 (/ a b))) 10.0)))

(defn- subject-of
  "The subject that moves when the source of a function is edited. A name that
  only a macro makes, unknown to the analysis, is part of its module's text."
  [g sym]
  (let [id (clj/definition-id (namespace sym) (name sym))]
    (if (some #(= id (:id %)) (:subjects g)) id (clj/module-id (namespace sym)))))

(defn- selected [g test-ids sym]
  (get-in (graph/select g {:rev 1 :deltas [{:id (subject-of g sym)}]} test-ids)
          [:value :selected]))

(defn- misses
  "Pairs [function test-namespace] observed but not selected."
  [selection observed]
  (for [[f tests] observed
        t (sort tests)
        :when (not (contains? (selection f) (clj/test-id t)))]
    [f t]))

(defn- without [g kind] (update g :edges #(vec (remove (comp #{kind} :kind) %))))

(defn- observations
  "The maps break_each.clj wrote, one after the other, each with a part of the
  functions broken."
  [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (let [parts (doall (take-while some? (repeatedly #(edn/read {:eof nil} r))))]
      (assoc (first parts)
             :broken (into {} (map :broken) parts)
             :complete? (every? :complete? parts)))))

(defn observed [root out]
  (let [data (observations out)
        t0 (System/nanoTime)
        g (analyze root)
        ms (quot (- (System/nanoTime) t0) 1000000)
        ran (mapv clj/test-id (keys (:tests data)))
        functions (get-in data [:kinds :function])
        ids (set (map :id (:subjects g)))
        selections (fn [g] (into {} (for [f functions] [f (selected g ran f)])))
        sel (selections g)
        called (get-in data [:trace :called])
        failed (into {} (for [[f r] (:broken data)] [f (keys (:failed r))]))
        always (for [e (:edges g) :when (= "*" (:to e))] (:from e))]
    (println "root" root)
    (println "analysis ms" ms "subjects" (count ids) "edges" (count (:edges g))
             "unresolved files" (:unresolved g) "edges by kind" (frequencies (map :kind (:edges g))))
    (println "var kinds" (update-vals (:kinds data) count))
    (println "test namespaces" (count ran) "not steady" (:not-steady data)
             "not loadable" (:src-refused data) (:test-refused data))
    (println "tests not known to the graph" (remove (set (edges/test-ids g)) ran))
    (println "functions not known to the graph"
             (remove #(ids (clj/definition-id (namespace %) (name %))) functions))
    (println "always moved" (count always) (sort always))
    (println "skipped share, one function changed:"
             (percent (reduce + (for [f functions] (- (count ran) (count (sel f)))))
                      (* (count ran) (count functions))) "%")
    (println "CALLED  functions" (count called) "pairs" (reduce + (map count (vals called)))
             "misses" (count (misses sel called)))
    (doseq [m (take 60 (misses sel called))] (println "  call miss" m))
    (when (seq failed)
      (println "BROKEN  functions" (count failed) "with a failing test" (count (filter seq (vals failed)))
               "pairs" (reduce + (map count (vals failed))) "complete" (:complete? data)
               "MISSES" (count (misses sel failed)))
      (doseq [m (take 60 (misses sel failed))] (println "  MISS" m (get-in data [:broken (first m)])))
      (println "timeouts" (for [[f r] (:broken data) [n k] (:failed r) :when (= :timeout k)] [f n]))
      (println "stuck" (for [[f r] (:broken data) :when (:stuck r)] [f (:stuck r)])))
    (println "CONTROL, one edge kind removed: call misses / failure misses")
    (doseq [k (remove #{:affects-all} edges/edge-kinds)
            :let [s (selections (without g k))]]
      (println "  without" k (count (misses s called)) "/" (count (misses s failed))))))

(defn- delete-tree [f]
  (doseq [x (reverse (file-seq (io/file f)))] (io/delete-file x true)))

(defn- lines [s] (remove str/blank? (str/split-lines s)))

(def release-files
  "Outside every classpath root of the measured libraries: a release or an
  editor uses them, a test only when it reads files."
  #{"VERSION" "version.edn" "build.clj" ".hive-project.edn"})

(defn- aside [root older newer]
  (fn [path]
    (or (contains? release-files path)
        (str/starts-with? path ".clj-kondo/")
        (and (= "deps.edn" path)
             (try (clj/same-basis? (git/git root "show" (str older ":deps.edn"))
                                   (git/git root "show" (str newer ":deps.edn"))
                                   [:test])
                  (catch Exception _ false))))))

(defn history [root n]
  (let [revs (vec (lines (git/git root "log" "--first-parent" "--format=%H" "-n" (str (inc n)))))
        dir (.toFile (Files/createTempDirectory "murmuration-history" (make-array FileAttribute 0)))
        graph-of (fn [rev]
                   (let [d (io/file dir rev)]
                     (try (git/export! root rev d)
                          (doseq [p ["src" "test"]] (.mkdirs (io/file d p)))
                          (let [t0 (System/nanoTime)
                                g (analyze d)]
                            [g (quot (- (System/nanoTime) t0) 1000000)])
                          (finally (delete-tree d)))))
        rows
        (loop [[newer older & _ :as revs] revs
               [new-graph new-ms] (graph-of (first revs))
               rows []]
          (if-not older
            rows
            (let [[old-graph old-ms] (graph-of older)
                  paths (git/changed-paths root older newer)
                  versions {:old old-graph :new new-graph :paths paths
                            :analysed? (fn [p] (and (clj/source-file? p)
                                                    (some #(str/starts-with? p %) ["src/" "test/"])))}
                  {:keys [change unknown]} (git/->change versions)
                  declared (git/->change (assoc versions :aside? (aside root older newer)))
                  tests (edges/test-ids new-graph)
                  aside-answer (graph/select [old-graph new-graph] (:change declared) tests)
                  t0 (System/nanoTime)
                  ans (graph/select [old-graph new-graph] change tests)
                  ms (/ (- (System/nanoTime) t0) 1e6)
                  code (graph/select [old-graph new-graph] (dissoc change :affects-all?) tests)]
              (recur (rest revs) [old-graph old-ms]
                     (conj rows {:rev (subs newer 0 8)
                                 :tests (count tests)
                                 :selected (count (get-in ans [:value :selected]))
                                 :code-only (count (get-in code [:value :selected]))
                                 :declared (count (get-in aside-answer [:value :selected]))
                                 :declared-all? (get-in aside-answer [:witness :affects-all?])
                                 :declared-unknown (:unknown declared)
                                 :all? (get-in ans [:witness :affects-all?])
                                 :reason (get-in ans [:witness :reason])
                                 :unknown unknown
                                 :analysis-ms new-ms
                                 :select-ms (Math/round (double ms))})))))
        total (reduce + (map :tests rows))
        median (fn [k] (nth (sort (map k rows)) (quot (count rows) 2) nil))]
    (io/delete-file dir true)
    (println "root" root "commits" (count rows))
    (println "test namespaces skipped" (percent (- total (reduce + (map :selected rows))) total) "%")
    (println "skipped with the release files aside"
             (percent (- total (reduce + (map :declared rows))) total) "%"
             "selected all" (count (filter :declared-all? rows))
             "because of" (take 10 (sort-by (comp - val) (frequencies (mapcat :declared-unknown rows)))))
    (println "skipped if only code counted" (percent (- total (reduce + (map :code-only rows))) total) "%")
    (println "selected all" (count (filter :all? rows))
             "nothing selected" (count (filter #(zero? (:selected %)) rows)))
    (println "reasons" (frequencies (map :reason (filter :all? rows))))
    (println "files that moved everything"
             (take 15 (sort-by (comp - val) (frequencies (mapcat :unknown rows)))))
    (println "median ms: analysis of one revision" (median :analysis-ms) "selection" (median :select-ms))
    (doseq [r rows] (println " " (pr-str (dissoc r :unknown))))))

(defn -main [command root arg]
  (case command
    "observed" (observed root arg)
    "history" (history root (parse-long arg)))
  (shutdown-agents))
