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
  what the change can reach since the last green run. A skipped test the user
  names (-n, -r, -v) always runs, and such a run records nothing. CI runs
  everything unless MURMURATION=on; MURMURATION=off runs everything. When
  murmuration cannot tell, it says so in one line and runs everything.

  cognitect.test-runner is provided by the project's own :test alias; this
  namespace does not bring it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [clojure.tools.namespace.find :as find]
            [cognitect.test-runner :as tr]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.run :as run])
  (:import (java.io File)
           (java.util StringTokenizer)))

(defn- mode [env]
  (some-> (get env "MURMURATION") str str/trim str/lower-case))

(defn- off? [env] (= "off" (mode env)))

(defn- ci-gate?
  "CI runs everything unless MURMURATION=on: the full suite stays the merge
  gate."
  [env]
  (and (not (str/blank? (get env "CI")))
       (not= "on" (mode env))))

(defn- narrowed?
  "Did an option of the runner narrow what runs? Only a run narrowed by no
  option may be recorded as the baseline."
  [options]
  (boolean (some #(seq (get options %))
                 [:dir :namespace :namespace-regex :var :include :exclude])))

(defn- forced?
  "A namespace or var the user named with -n, -r or -v always runs, even when
  murmuration would skip it."
  [options ns-name]
  (let [nses (:namespace options)
        vars (:var options)
        regs (:namespace-regex options)]
    (boolean
     (or (contains? nses ns-name)
         (some (fn [v]
                 (and (namespace v) (= ns-name (symbol (namespace v)))))
               vars)
         (some (fn [r] (re-matches r (name ns-name))) regs)))))

(defn decide
  "What runs, whether the result may be recorded, and which state that record
  holds. Pure.
    :options    parsed options of cognitect.test-runner
    :candidates namespaces (symbols) those options select, before murmuration
    :plan       murmuration.run/plan result, or nil when there is none to use
    :baseline   the usable recorded state, or nil
    :recorded   the recorded state when one exists, usable or not
    :state      the state of the project computed BEFORE the run
    :failure    a line saying why murmuration could not select, if it could not
    :env        the environment map, as System/getenv gives it
  Returns {:mode :all|:select :delegate? bool :run [sym] :skip [sym]
           :record? bool :state state-or-nil :lines [string]}.
  Only a state computed before the run is ever recorded: a file saved while
  the tests run must not be recorded as green."
  [{:keys [options candidates plan recorded baseline state failure env]}]
  (let [options (or options {})
        candidates (vec (sort (distinct candidates)))
        total (count candidates)
        narrowed (narrowed? options)
        all-line (fn [why]
                   (str "murmuration: all " total " test namespaces"
                        (when why (str ", " why))))]
    (cond
      (off? env)
      {:mode :all :delegate? true :run candidates :skip [] :record? false
       :state nil
       :lines [(all-line "MURMURATION=off")]}

      (ci-gate? env)
      {:mode :all :delegate? true :run candidates :skip [] :record? false
       :state nil
       :lines [(all-line "CI")]}

      failure
      {:mode :all :delegate? false :run candidates :skip [] :record? false
       :state nil
       :lines [(all-line (str "murmuration failed, running everything: " failure))]}

      (nil? baseline)
      {:mode :all :delegate? false :run candidates :skip []
       :record? (and (not narrowed) (some? state))
       :state (when-not narrowed state)
       :lines [(all-line (if recorded
                           (str "the recorded baseline no longer applies ("
                                (str/join ", " (map name (baseline/differing-keys recorded state)))
                                ")")
                           "no baseline recorded yet"))]}

      :else
      (let [skipped (set (remove #(forced? options %) (:skip plan)))
            run-set (vec (remove skipped candidates))]
        {:mode :select
         :delegate? false
         :run run-set
         :skip (vec (filter skipped candidates))
         :record? (and (not narrowed) (some? state))
         :state (when-not narrowed state)
         :lines
         (if (:all? plan)
           [(all-line (str "everything runs: " (:all? plan)
                           (when (seq (:because plan))
                             (str " " (str/join ", " (distinct (:because plan)))))))]
           [(str "murmuration: " (count run-set) " of " total
                 " test namespaces, " (count (filter skipped candidates))
                 " not reached by the change since the last green run")])}))))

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

(defn- one-line [t]
  (-> (or (ex-message t) (str t))
      (str/replace #"\s+" " ")
      str/trim))

(defn- classpath-entries []
  (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path")
                                     File/pathSeparator)))

(defn- plan-for
  "The plan from the last green tree to the working tree. The state of the
  project is computed here, before any test runs, and travels on the decision's
  :state so a run records exactly what it tested. A failure carries no state,
  so nothing is recorded."
  [root options env]
  (let [candidates (candidate-namespaces options root)]
    (if (or (off? env) (ci-gate? env))
      (decide {:options options :candidates candidates :env env})
      (try
        (let [state (baseline/state root {} (classpath-entries))
              recorded (baseline/load root)
              usable (when (baseline/usable? recorded state) recorded)]
          (if usable
            (decide {:options options :candidates candidates :env env
                     :recorded recorded :baseline usable :state state
                     :plan (run/plan {:root root
                                      :since (:tree usable)
                                      :tree (:tree state)
                                      :classpath (classpath-entries)})})
            (decide {:options options :candidates candidates :env env
                     :recorded recorded :baseline nil :state state})))
        (catch Throwable t
          (decide {:options options :candidates candidates :env env
                   :failure (one-line t)}))))))

(defn- record! [root decision]
  (when (and (:record? decision) (some? (:state decision)))
    (try
      (baseline/save! root (:state decision))
      (catch Throwable t
        (println "murmuration: the baseline could not be recorded:" (one-line t))))))

(defn execute
  "Run the runner for arguments `args` in directory `root` with environment
  `env`; the work `-main` does, returning the exit code. `runner` is what runs
  the tests (cognitect.test-runner/test), an argument so a test can stand in
  for it."
  ([args env root] (execute args env root tr/test))
  ([args env root runner]
   (let [{:keys [options errors]} (cli/parse-opts args tr/cli-options)]
     (if (or errors (:test-help options))
       1
       (let [decision (plan-for root options env)
             opts (dissoc options :test-help)]
         (doseq [line (:lines decision)] (println line))
         (flush)
         (let [result (try
                        (if (= :select (:mode decision))
                          (let [names (:run decision)]
                            (if (empty? names)
                              {:pass 1 :fail 0 :error 0}
                              (runner (assoc opts
                                             :namespace (set names)
                                             :namespace-regex nil))))
                          (runner opts))
                        (catch Throwable t
                          (println "murmuration: the test run raised:" (one-line t))
                          {:fail 1}))
               failed (+ (or (:fail result) 0) (or (:error result) 0))
               ok? (zero? failed)]
           (when ok? (record! root decision))
           (if ok? 0 1)))))))

(defn -main
  "Entry point, with the options of cognitect.test-runner."
  [& args]
  (let [{:keys [errors options]} (cli/parse-opts args tr/cli-options)]
    (if (or errors (:test-help options))
      (do (apply tr/-main args) nil)
      (let [code (try (execute args (System/getenv) "." tr/test)
                      (catch Throwable t
                        (println "murmuration: the test run raised:" (one-line t))
                        1))]
        (shutdown-agents)
        (System/exit code)))))
