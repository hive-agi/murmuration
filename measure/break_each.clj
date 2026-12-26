;; Measurement A, run inside the JVM of the measured library, in its directory:
;;   java -cp <classpath of :test> clojure.main -i break_each.clj -e '(break-each/-main "out.edn")'
;; It needs clojure.test only. For every function var of src it records
;;   :called  test namespaces that called it while they ran
;;   :failed  test namespaces that fail when its root value throws
;; and it counts the vars that cannot be broken this way. A second argument
;; "trace" stops before breaking; "k/n" breaks only every n-th function from k.
(ns break-each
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

(defn- kind [^clojure.lang.Var v]
  (let [m (meta v)
        x (when (.isBound v) (var-get v))]
    (cond (:macro m) :macro
          (:protocol m) :protocol-method
          (instance? clojure.lang.MultiFn x) :multimethod
          (not (fn? x)) :value
          (:inline m) :inlined
          :else :function)))

(defn- with-root [v f thunk]
  (let [original (var-get v)]
    (alter-var-root v (constantly f))
    (try (thunk) (finally (alter-var-root v (constantly original))))))

(def ^:private terminal (java.io.PrintWriter. System/err true))
(defn- say [& xs] (.println ^java.io.PrintWriter terminal (str/join " " xs)))

(defn- traced
  "Which test namespaces call which function. Every function is wrapped at once."
  [functions tests timeout-ms]
  (let [now (atom nil)
        seen (atom {})
        originals (into {} (map (juxt identity var-get)) functions)]
    (doseq [[v original] originals]
      (alter-var-root v (constantly
                         (fn [& args]
                           (swap! seen update (symbol v) (fnil conj #{}) @now)
                           (apply original args)))))
    (try
      (let [results (into {} (for [n tests] (do (reset! now n) [n (run-ns n timeout-ms)])))]
        {:called @seen :results results})
      (finally
        (doseq [[v original] originals] (alter-var-root v (constantly original)))))))

(defn -main [out & [mode]]
  (let [src (load-all (ns-names "src"))
        loaded (load-all (ns-names "test"))
        tests (vec (filter has-tests? (:loaded loaded)))
        timed (into {} (for [n tests
                             :let [t0 (System/nanoTime)
                                   r (run-ns n 300000)]]
                         [n {:result r :ms (quot (- (System/nanoTime) t0) 1000000)}]))
        again (into {} (for [n tests] [n (run-ns n 300000)]))
        steady (vec (filter #(= :pass (:result (timed %)) (again %)) tests))
        vars (for [n (:loaded src) v (vals (ns-interns n))] v)
        by-kind (group-by kind vars)
        functions (sort-by (comp str symbol) (:function by-kind))
        limit #(+ 5000 (* 5 (:ms (timed %))))
        base {:src-refused (:refused src) :test-refused (:refused loaded)
              :tests timed :not-steady (vec (remove (set steady) tests))
              :kinds (update-vals by-kind #(vec (sort (map symbol %))))}
        save (fn [m] (spit out (pr-str (merge base m))))
        _ (say "tests" (count tests) "steady" (count steady) "suite ms"
               (reduce + (map :ms (vals timed))) "kinds" (update-vals by-kind count)
               "not steady" (remove (set steady) tests)
               "refused" (:refused src) (:refused loaded))
        trace (traced functions tests 300000)]
    (save {:trace trace})
    (say "traced" (count (:called trace)) "of" (count functions))
    (when-not (= mode "trace")
      (loop [fs (if-let [[k n] (when mode (map parse-long (str/split mode (re-pattern "/"))))]
                  (keep-indexed (fn [i f] (when (= k (mod i n)) f)) functions)
                  functions)
             broken {}
             i 1]
        (if-let [v (first fs)]
          (let [s (symbol v)
                r (with-root v
                    (fn [& _] (throw (ex-info "broken on purpose" {:broken s})))
                    #(into {} (for [n steady
                                    :let [r (run-ns n (limit n))]
                                    :when (not= :pass r)]
                                [n r])))
                ;; did the damage outlive the break?
                stuck (vec (for [n (keys r) :when (not= :pass (run-ns n (limit n)))] n))
                broken (assoc broken s (cond-> {:failed r} (seq stuck) (assoc :stuck stuck)))]
            ;; one line each, so a machine that dies loses one function
            (println "BROKE" (pr-str {:broken (select-keys broken [s])}))
            (flush)
            (when (zero? (mod i 10))
              (say i "/" (count functions) (java.time.LocalTime/now))
              (save {:trace trace :broken broken}))
            (recur (rest fs) broken (inc i)))
          (save {:trace trace :broken broken :complete? true}))))
    (say "done")
    (System/exit 0)))
