(ns compare
  "Measurement C: com.fulcrologic/test-filter, used as a library, judged by the
  same observations as murmuration. Run in the directory of the measured
  library:  java -cp <this classpath> clojure.main -m compare <out.edn>"
  (:refer-clojure :exclude [compare])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [com.fulcrologic.test-filter.core :as tf]))

(defn- observations [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (let [parts (doall (take-while some? (repeatedly #(edn/read {:eof nil} r))))]
      (assoc (first parts) :broken (into {} (map :broken) parts)))))

(defn -main [file]
  (let [data (observations file)
        t0 (System/nanoTime)
        graph (tf/analyze! :paths ["src" "test"] :verbose false)
        ms (quot (- (System/nanoTime) t0) 1000000)
        _ (tf/mark-all-verified! graph)
        known (:content-hashes graph)
        ran (keys (:tests data))
        functions (get-in data [:kinds :function])
        unknown (remove #(contains? known %) functions)
        select (fn [f]
                 (->> (tf/select-tests :graph (assoc-in graph [:content-hashes f] "changed"))
                      :tests
                      (into #{} (map (comp symbol namespace)))))
        selection (into {} (for [f functions :when (contains? known f)] [f (select f)]))
        called (get-in data [:trace :called])
        failed (into {} (for [[f r] (:broken data)] [f (keys (:failed r))]))
        misses (fn [observed]
                 (for [[f tests] observed
                       :when (selection f)
                       t (sort tests)
                       :when (not (contains? (selection f) t))]
                   [f t]))
        pairs #(reduce + (map (comp count val) (filter (comp selection key) %)))
        skipped (reduce + (for [s (vals selection)] (count (remove s ran))))]
    (println "test-filter on" (System/getProperty "user.dir"))
    (println "analysis ms" ms "nothing changed selects"
             (count (:tests (tf/select-tests :graph graph))))
    (println "functions" (count functions) "not in its graph" (count unknown) unknown)
    (println "skipped share, one function changed:"
             (format "%.1f %%" (/ (* 100.0 skipped) (max 1 (* (count ran) (count selection))))))
    (println "CALLED pairs" (pairs called) "misses" (count (misses called)))
    (println "BROKEN functions" (count failed) "pairs" (pairs failed) "MISSES" (count (misses failed)))
    (println "functions with a missed failure" (count (distinct (map first (misses failed)))))
    (doseq [m (take 40 (misses (if (seq failed) failed called)))] (println "  miss" m)))
  (shutdown-agents))
