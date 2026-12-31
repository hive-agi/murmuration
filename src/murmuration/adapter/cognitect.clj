(ns murmuration.adapter.cognitect
  "cognitect.test-runner with murmuration in front of it: the same options, the
  same runner, only the test namespaces the change cannot reach left out.

  A project adds one dependency and changes one line of its :test alias:

    :aliases {:test {:extra-paths [\"test\"]
                     :extra-deps {io.github.cognitect-labs/test-runner
                                  {:git/tag \"v0.5.1\" :git/sha \"dfb30dd\"}
                                  murmuration/murmuration {:local/root \"../..\"}}
                     :main-opts [\"-m\" \"murmuration.adapter.cognitect\"]}}

  Then `clojure -M:test` is the project's own test command, and it runs only
  what the change can reach since the last green run. A test the user names
  (-n, -r, -v) is the runner's own business: the original options go to it
  unchanged, no plan, nothing recorded. CI runs everything unless
  MURMURATION=on; MURMURATION=off runs everything. When murmuration cannot
  tell, it says so in one line and runs everything.

  cognitect.test-runner is provided by the project's own :test alias; this
  namespace does not bring it. The shared selection lives in
  murmuration.adapter.selection."
  (:require [clojure.java.io :as io]
            [clojure.tools.cli :as cli]
            [clojure.tools.namespace.find :as find]
            [cognitect.test-runner :as tr]
            [murmuration.adapter.load-error :as load-error]
            [murmuration.adapter.project-names :as project-names]
            [murmuration.adapter.selection :as selection]
            [murmuration.outcome :as outcome]
            [murmuration.run :as run]))

(defn- narrowed?
  "Did an option of the runner narrow what runs? Only a run narrowed by no
  option may be recorded as the baseline."
  [options]
  (boolean (some #(seq (get options %))
                 [:dir :include :exclude])))

(defn- named?
  "Did the user name the tests with -n, -r or -v? Then the runner gets the
  original options unchanged: no plan, nothing recorded."
  [options]
  (boolean (some #(seq (get options %)) [:namespace :namespace-regex :var])))

(defn candidate-namespaces
  "The namespaces the options of cognitect.test-runner select in `root`,
  before murmuration: the namespaces in the directories, filtered as its own
  ns-filter filters them."
  ([options] (candidate-namespaces options "."))
  ([options root]
   (let [dirs (or (:dir options) #{"test"})
         found (->> dirs
                    (map #(io/file root %))
                    (mapcat find/find-namespaces-in-dir)
                    distinct)
         nses (:namespace options)
         regs (:namespace-regex options)]
     (vec (sort
           (if (or (seq nses) (seq regs))
             (filter #(or (contains? nses %)
                          (some (fn [r] (re-matches r (name %))) regs))
                     found)
             (filter #(re-matches #".*-test$" (name %)) found)))))))

(defn- own-namespace?
  "A predicate: is a namespace of this name the project's own? Asked only when a
  namespace did not load."
  [options root]
  (let [{:keys [paths test-paths]} (try (run/settings root) (catch Exception _unreadable nil))]
    (project-names/own-namespace? root (concat paths test-paths (or (:dir options) ["test"])) [])))

(defn- say-load-error
  "Say why a test namespace did not load, or that the run threw `t`; the outcome."
  [t own? sentence]
  (if-let [cause (load-error/cause t own?)]
    (do (run! println (outcome/lines [cause])) :not-run)
    (do (println sentence (load-error/text t)) :failed)))

(defn- run-loaded
  "The outcome of `run`, which loads the test namespaces `names` and runs them.
  One of them whose load did not come to its end, though nothing was thrown here,
  is said and is no green run."
  [run names own?]
  (try
    (let [[result load-error] (load-error/watch-loads run)
          failed (+ (or (:fail result) 0) (or (:error result) 0))
          ended (doall (for [n names, :let [t (load-error n)] :when t]
                         (say-load-error t own? (str "murmuration: " n " does not load:"))))]
      (cond (or (pos? failed) (some #{:failed} ended)) :failed
            (seq ended) :not-run
            :else :green))
    (catch Throwable t
      (say-load-error t own? "murmuration: the test run raised:"))))

(defn execute
  "Run the runner for arguments `args` in directory `root` with environment
  `env`; the work `-main` does, returning the exit code. `runner` is what runs
  the tests (cognitect.test-runner/test), an argument so a test can stand in
  for it. The runner loads every namespace before the first test, so a missing
  dependency means that none ran: 2, not 1."
  ([args env root] (execute args env root tr/test))
  ([args env root runner]
   (let [{:keys [options errors]} (cli/parse-opts args tr/cli-options)]
     (if (or errors (:test-help options))
       1
       (let [candidates (candidate-namespaces options root)
             decision (selection/plan-for
                       {:root root
                        :candidates candidates
                        :named? (named? options)
                        :narrowed? (narrowed? options)
                        :env env})
             opts (dissoc options :test-help)
             names (if (= :select (:mode decision)) (:run decision) candidates)
             run (cond
                   (not= :select (:mode decision)) #(runner opts)
                   (empty? names) (constantly {:pass 1 :fail 0 :error 0})
                   :else #(runner (assoc opts :namespace (set names) :namespace-regex nil)))]
         (doseq [line (:lines decision)] (println line))
         (flush)
         (let [own? (delay (own-namespace? options root))
               ended (run-loaded run names #(@own? %))]
           (when (= :green ended) (selection/record! root decision))
           (outcome/exit-codes ended)))))))

(defn -main
  "Entry point, with the options of cognitect.test-runner."
  [& args]
  (let [{:keys [errors options]} (cli/parse-opts args tr/cli-options)]
    (if (or errors (:test-help options))
      (do (apply tr/-main args) nil)
      (let [code (try (execute args (System/getenv) "." tr/test)
                      (catch Throwable t
                        (println "murmuration: the test run raised:" (selection/one-line t))
                        1))]
        (shutdown-agents)
        (System/exit code)))))
