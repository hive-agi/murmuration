(ns judge
  "Judge a break matrix, merged from the out.edn files of several shards, the
  way evaluate.clj `observed` does, and list every function of :function kind
  that has no BROKE line.
    clojure -M:test -m judge <checkout> <outside-dir-or-empty> <out1.edn> [<out2.edn> ...]"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [murmuration.adapter.clojure :as clj]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]))

(defn- percent [a b] (if (zero? b) 0.0 (/ (Math/round (* 1000.0 (/ a b))) 10.0)))

(defn- parts [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (doall (take-while some? (repeatedly #(edn/read {:eof nil} r))))))

(defn- observations [files]
  (let [all (mapcat parts files)
        first-map (first all)]
    (assoc first-map
           :broken (into {} (map :broken) all)
           :complete? (every? :complete? all)
           :shards (vec (for [f files p (parts f)]
                          {:file (str f) :complete? (boolean (:complete? p))
                           :broken (count (:broken p))})))))

(defn- subject-of [g sym]
  (let [id (clj/definition-id (namespace sym) (name sym))]
    (if (some #(= id (:id %)) (:subjects g)) id (clj/module-id (namespace sym)))))

(defn run [root outside files]
  (let [data (observations files)
        t0 (System/nanoTime)
        g (clj/analyze {:root root :paths ["src"] :test-paths ["test"]
                        :outside (when (seq outside) outside)})
        ms (quot (- (System/nanoTime) t0) 1000000)
        ran (mapv clj/test-id (keys (:tests data)))
        functions (get-in data [:kinds :function])
        ids (set (map :id (:subjects g)))
        sel (into {} (for [f functions]
                       [f (get-in (graph/select g {:rev 1 :deltas [{:id (subject-of g f)}]} ran)
                                  [:value :selected])]))
        called (get-in data [:trace :called])
        failed (into {} (for [[f r] (:broken data)] [f (keys (:failed r))]))
        misses (fn [obs]
                 (for [[f tests] obs
                       t (sort tests)
                       :when (not (contains? (sel f) (clj/test-id t)))]
                   [f t]))
        unbroken (vec (sort (remove (set (keys failed)) functions)))
        skipped (reduce + (for [f functions] (- (count ran) (count (sel f)))))]
    (println "root" root "outside" outside "shards" (count files))
    (println "shard parts" (pr-str (:shards data)) "complete" (:complete? data))
    (println "analysis ms" ms "subjects" (count (:subjects g)) "edges" (count (:edges g))
             "unresolved" (:unresolved g) "edges by kind" (frequencies (map :kind (:edges g))))
    (println "var kinds" (update-vals (:kinds data) count))
    (println "test namespaces" (count ran) "not steady" (:not-steady data)
             "not loadable" (:src-refused data) (:test-refused data))
    (println "tests not known to the graph" (remove (set (edges/test-ids g)) ran))
    (println "functions not known to the graph"
             (remove #(ids (clj/definition-id (namespace %) (name %))) functions))
    (println "skipped share, one function changed:" (percent skipped (* (count ran) (count functions))) "%")
    (println "CALLED  functions" (count called) "pairs" (reduce + (map count (vals called)))
             "misses" (count (misses called)))
    (doseq [m (take 40 (misses called))] (println "  call miss" m))
    (println "BROKEN  functions" (count failed) "of" (count functions)
             "with a failing test" (count (filter seq (vals failed)))
             "pairs" (reduce + (map count (vals failed)))
             "complete" (:complete? data) "MISSES" (count (misses failed)))
    (doseq [m (take 80 (misses failed))] (println "  MISS" m (get-in data [:broken (first m)])))
    (println "timeouts" (for [[f r] (:broken data) [n k] (:failed r) :when (= :timeout k)] [f n]))
    (println "stuck" (for [[f r] (:broken data) :when (:stuck r)] [f (:stuck r)]))
    (println "functions without a BROKE line" (count unbroken) unbroken)))

(defn -main [root outside & files]
  (run root outside files)
  (shutdown-agents))
