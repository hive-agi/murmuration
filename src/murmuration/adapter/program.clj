(ns murmuration.adapter.program
  "Programs of other runtimes: start one in the project and read its answer."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import (java.io IOException)))

(defn- not-started [argv cause]
  (ex-info (str "murmuration: cannot start " (first argv) "; is it installed and on the PATH?")
           {:argv argv} cause))

(defn output
  "What the program `argv` prints on stdout when it is run in `root`, or an
  exception with its own message."
  [root argv]
  (let [{:keys [exit out err]} (try (apply shell/sh (concat argv [:dir (io/file root)]))
                                    (catch IOException e (throw (not-started argv e))))]
    (when-not (zero? exit)
      (throw (ex-info (str "murmuration: " (first argv) " failed: "
                           (last (str/split-lines (str/trim (str out "\n" err)))))
                      {:argv argv :exit exit})))
    out))

(defn- start! ^Process [root argv env]
  (let [builder (doto (ProcessBuilder. ^java.util.List (mapv str argv))
                  (.directory (io/file root))
                  (.redirectErrorStream true))]
    (.putAll (.environment builder) env)
    (try (.start builder)
         (catch IOException e (throw (not-started argv e))))))

(defn verdict
  "Run the program `argv` in `root` with `env` added to its environment, and
  print what it prints. Returns {:exit :marked}: the exit code, and the rest of
  each line that begins with `mark`, which is not printed."
  [{:keys [root argv env mark]}]
  (let [process (start! root argv (or env {}))]
    (.close (.getOutputStream process))
    (with-open [lines (io/reader (.getInputStream process))]
      (let [marked (reduce (fn [acc line]
                             (if (and mark (str/starts-with? line mark))
                               (conj acc (str/trim (subs line (count mark))))
                               (do (println line) acc)))
                           [] (line-seq lines))]
        (flush)
        {:exit (.waitFor process) :marked marked}))))

(defn mark
  "A text that no test prints by accident."
  []
  (str "murmuration-" (random-uuid)))
