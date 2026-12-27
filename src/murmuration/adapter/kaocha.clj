(ns murmuration.adapter.kaocha
  "Kaocha plugin: the project's normal kaocha run, only the tests a change
  reaches.

  A project adds murmuration to its test alias and one line to its tests.edn:

    :plugins [:murmuration.adapter.kaocha/plugin]

  pre-load decides from the recorded baseline and the working tree what runs,
  before any test namespace loads; the decision travels on the config under
  :murmuration/decision, and on the test plan and the result that follow it.
  post-load marks the namespaces the plan skips as skipped through kaocha's
  own :kaocha.testable/skip, so focus, skip, suites, ns-patterns and reporters
  keep working; nothing else is touched, and another test type is not skipped.
  post-run records the state computed in pre-load when the run was green.

  MURMURATION=off, CI without MURMURATION=on, watch mode, and tests named on
  the command line (suite ids, --focus, --focus-meta) run everything and record
  nothing. --skip and --skip-meta on the command line apply the plan and record
  nothing. Filters in tests.edn are the project's normal run: the plan applies
  and the run is recorded. When murmuration itself fails, one line says so and
  everything runs."
  (:require [clojure.string :as str]
            [kaocha.core-ext :as kext]
            [kaocha.load :as load]
            [kaocha.plugin :refer [defplugin]]
            [kaocha.result :as result]
            [kaocha.testable :as testable]
            [murmuration.adapter.selection :as selection]))

(defn- root-of [config]
  (or (:murmuration/root config) (System/getProperty "user.dir")))

(defn- env-of [config]
  (or (:murmuration/env config) (System/getenv)))

(defn- cli-options [config] (:kaocha/cli-options config))

(defn- named?
  "Did the user name tests on the command line: suite ids, --focus or
  --focus-meta?"
  [config]
  (let [opts (cli-options config)]
    (boolean (or (seq (:kaocha/cli-args config))
                 (seq (:focus opts))
                 (seq (:focus-meta opts))))))

(defn- narrowed?
  "Did a command-line --skip or --skip-meta narrow the run?"
  [config]
  (let [opts (cli-options config)]
    (boolean (or (seq (:skip opts))
                 (seq (:skip-meta opts))))))

(defn- candidate-namespaces
  "The namespaces kaocha would run from its clojure.test suites, before
  murmuration. Other suite types are not known here and are not counted."
  [config]
  (vec
   (sort
    (distinct
     (for [suite (:kaocha/tests config)
           :when (and (= :kaocha.type/clojure.test (:kaocha.testable/type suite))
                      (not (:kaocha.testable/skip suite)))
           ns-sym (load/find-test-nss (:kaocha/test-paths suite)
                                      (map kext/regex (:kaocha/ns-patterns suite)))
           :when (symbol? ns-sym)]
       ns-sym)))))

(defn- runner-state
  "The parts of the config that decide what runs: :kaocha/tests, the
  :kaocha.filter/* keys and :kaocha/bindings. A profile or #env value can
  change them without a change to tests.edn. A --skip or --skip-meta on the
  command line overwrote that key in the config; it is the user's narrowing,
  not the project's configuration, so it does not enter the digest."
  [config]
  (let [opts (cli-options config)
        cli-keys (cond-> #{}
                   (seq (:skip opts)) (conj :kaocha.filter/skip)
                   (seq (:skip-meta opts)) (conj :kaocha.filter/skip-meta)
                   (seq (:focus opts)) (conj :kaocha.filter/focus)
                   (seq (:focus-meta opts)) (conj :kaocha.filter/focus-meta))]
    {:runner (selection/digest
              {:tests (:kaocha/tests config)
               :filter (apply dissoc
                              (select-keys config [:kaocha.filter/skip :kaocha.filter/focus
                                                   :kaocha.filter/skip-meta :kaocha.filter/focus-meta])
                              cli-keys)
               :bindings (:kaocha/bindings config)})}))

(defn- all-line [n why]
  (str "murmuration: all " n " test namespaces, " why))

(defn- step-aside-decision [candidates why]
  {:mode :all :delegate? false :run candidates :skip [] :record? false
   :state nil
   :lines [(all-line (count candidates) why)]})

(defn- decision
  "What runs for this config, computed in pre-load, before any test namespace
  loads. Never throws: a failure of murmuration becomes one line and
  everything runs."
  [config]
  (let [env (env-of config)]
    (try
      (let [candidates (candidate-namespaces config)]
        (cond
          (:kaocha/watch? config)
          (step-aside-decision candidates "watch mode")

          :else
          (selection/plan-for
           {:root (root-of config)
            :candidates candidates
            :named? (named? config)
            :narrowed? (narrowed? config)
            :runner-state (runner-state config)
            :env env})))
      (catch Throwable t
        (selection/decide {:candidates [] :named? false :narrowed? false :env env
                           :failure (selection/one-line t)})))))

(defn- skip-ns?
  [skip-set testable]
  (and (= :kaocha.type/ns (:kaocha.testable/type testable))
       (not (:kaocha.testable/load-error testable))
       (contains? skip-set
                  (or (:kaocha.ns/name testable)
                      (when-let [id (:kaocha.testable/id testable)]
                        (symbol (name id)))))))

(defn- mark-skipped
  "Set :kaocha.testable/skip true on testables of type :kaocha.type/ns whose
  namespace is in skip-set and that have no load error, at any depth. Nothing
  else is touched."
  [testable skip-set]
  (let [testable (if (skip-ns? skip-set testable)
                   (assoc testable :kaocha.testable/skip true)
                   testable)]
    (if-let [children (seq (:kaocha.test-plan/tests testable))]
      (assoc testable :kaocha.test-plan/tests
             (mapv #(mark-skipped % skip-set) children))
      testable)))

(defn- all-testables
  "Every testable of the result tree, at any depth: the run results and the
  test plan below a skipped testable, the skipped ones included."
  [result-map]
  (letfn [(walk [t]
            (cons t (mapcat walk (concat (:kaocha.result/tests t)
                                         (:kaocha.test-plan/tests t)))))]
    (mapcat walk (:kaocha.result/tests result-map))))

(defn- filter-meta-keys
  "The keys of a :kaocha.filter/focus-meta or :kaocha.filter/skip-meta value of
  `result-map` and of each of its suites."
  [result-map kind]
  (vec (distinct
        (mapcat (fn [m] (map keyword (or (get m kind) [])))
                (cons result-map (:kaocha.result/tests result-map))))))

(defn- meta-marked?
  "Is any key of `keys` truthy in the :kaocha.testable/meta of a testable of
  `result-map`, at any depth, skipped ones included?"
  [result-map keys]
  (boolean
   (some (fn [t]
           (let [m (:kaocha.testable/meta t)]
             (and (map? m) (some #(get m %) keys))))
         (all-testables result-map))))

(defn- green? [result-map]
  (and (not (some :kaocha.testable/load-error (all-testables result-map)))
       (let [totals (result/totals (:kaocha.result/tests result-map))]
         (zero? (+ (or (:kaocha.result/error totals) 0)
                   (or (:kaocha.result/fail totals) 0))))))

(defn- focused-line [keys]
  (str "murmuration: nothing recorded, a :kaocha.filter/focus-meta key ("
       (str/join " " keys) ") selected tests and the rest did not run"))

(defn- safe [f fallback]
  (try (f) (catch Throwable t
             (println "murmuration:" (selection/one-line t))
             fallback)))

(defplugin murmuration.adapter.kaocha/plugin
  "Runs only the test namespaces a change can reach."
  (pre-load [config]
    (safe #(assoc config :murmuration/decision (decision config))
          config))

  (post-load [test-plan]
    (safe
     (fn []
       (let [decision (:murmuration/decision test-plan)]
         (doseq [line (:lines decision)] (println line))
         (flush)
         (let [skip-set (set (:skip decision))]
           (if (seq skip-set)
             (update test-plan :kaocha.test-plan/tests
                     (fn [tests]
                       (mapv #(mark-skipped % skip-set) tests)))
             test-plan))))
     test-plan))

  (post-run [result-map]
    (safe
     (fn []
       (let [focus-keys (filter-meta-keys result-map :kaocha.filter/focus-meta)
             hit (when (seq focus-keys)
                   (filter #(meta-marked? result-map [%]) focus-keys))]
         (cond
           (seq hit)
           (println (focused-line (vec hit)))

           (green? result-map)
           (selection/record! (root-of result-map) (:murmuration/decision result-map))))
       result-map)
     result-map)))
