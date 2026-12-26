;; Run in the directory of a measured library, with its classpath and with
;; murmuration's src in front of it:
;;   java -cp <src>:<classpath> clojure.main -i outside.clj
;; Prints, as one map of path to text, the source of the dependencies that call
;; back into the library.
(ns outside
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.classpath :as classpath])
  (:import (java.util StringTokenizer)))

(let [here (.getCanonicalPath (io/file "."))
      entries (->> (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path") ":"))
                   (map #(.getCanonicalPath (io/file %)))
                   (remove #(str/starts-with? % (str here "/"))))
      modules (set (map classpath/path->ns (keys (classpath/sources ["src" "test"]))))
      t0 (System/nanoTime)
      sources (dissoc (classpath/sources entries) "murmuration/adapter/classpath.clj")
      found (classpath/callbacks sources modules)]
  (println "entries" (count entries) "sources" (count sources) "modules" (count modules)
           "calling back" (count found) "ms" (quot (- (System/nanoTime) t0) 1000000))
  (println (sort (keys found)))
  (prn found))
