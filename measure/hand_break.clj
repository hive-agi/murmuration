(ns hand-break
  "Run the tests of a checkout whose source was broken by hand, one test
  namespace at a time, and print one EDN map of what failed. The variant's
  broken var is named by the caller.
    java -cp <classpath> clojure.main -i hand_break.clj -e '(hand-break/-main (quote some.ns/broken-var))'"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]))

(defn- ns-names [dir]
  (sort (for [^java.io.File f (file-seq (io/file dir))
              :when (and (.isFile f)
                         (or (str/ends-with? (.getName f) ".clj")
                             (str/ends-with? (.getName f) ".cljc"))
                         (not (str/includes? (str f) ".clj-kondo")))
              :let [form (with-open [r (java.io.PushbackReader. (io/reader f))]
                           (binding [*read-eval* false]
                             (read {:read-cond :allow :eof nil} r)))]
              :when (and (seq? form) (= 'ns (first form)))]
          (second form))))

(defn- load-all [names]
  (reduce (fn [acc n]
            (try (require n) (update acc :loaded conj n)
                 (catch Throwable t
                   (assoc-in acc [:refused n] (str (class t) ": " (ex-message t))))))
          {:loaded [] :refused {}}
          names))

(defn- has-tests? [n] (some (comp :test meta) (vals (ns-interns n))))

(def ^:private silent
  (java.io.PrintWriter. (java.io.OutputStream/nullOutputStream)))

(defn- run-ns
  "Run one test namespace: :pass, :fail or :timeout."
  [n timeout-ms]
  (let [bad (atom 0)
        thunk (fn []
                (binding [test/report (fn [m] (when (#{:fail :error} (:type m)) (swap! bad inc)))
                          test/*test-out* silent
                          *out* silent
                          *err* silent]
                  (try (test/test-ns n)
                       (catch Throwable _ (swap! bad inc)))))
        t (doto (Thread. ^Runnable (bound-fn* thunk)) (.setDaemon true) (.start))]
    (.join t (long timeout-ms))
    (cond (.isAlive t) (do (.interrupt t) (.join t 2000) :timeout)
          (pos? @bad) :fail
          :else :pass)))

(defn run
  "Run the tests of the checkout in the current directory; one namespace
  twice. Returns the map the report prints."
  [broken-sym]
  (let [src (load-all (ns-names "src"))
        loaded (load-all (ns-names "test"))
        tests (vec (filter has-tests? (:loaded loaded)))
        results (into {} (for [n tests] [n (run-ns n 300000)]))
        again (into {} (for [n tests] [n (run-ns n 300000)]))
        failed (into {} (for [[n r] results :when (not= :pass r)] [n r]))
        again-failed (into {} (for [[n r] again :when (not= :pass r)] [n r]))]
    {:broken (symbol broken-sym)
     :src-refused (:refused src)
     :test-refused (:refused loaded)
     :failed failed
     :failed-again again-failed
     :tests (count tests)}))

(defn -main [broken-sym]
  (println "HAND-BROKE" (pr-str (run broken-sym)))
  (flush)
  (System/exit 0))
