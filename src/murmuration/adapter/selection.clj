(ns murmuration.adapter.selection
  "What the test runner adapters share: the environment gates, the state
  before a run, the decision what runs, the one line, the classpath, a digest
  and the record.

  An adapter supplies the namespaces its runner would run and whether the
  user named tests or narrowed the run. selection reads the recorded
  baseline, computes the plan from it to the working tree, and decides what
  runs and what may be recorded."
  (:require [clojure.string :as str]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.outcome :as outcome]
            [murmuration.run :as run])
  (:import (java.io File)
           (java.util StringTokenizer)))

(defn- mode [env]
  (some-> (get env "MURMURATION") str str/trim str/lower-case))

(defn off? [env] (= "off" (mode env)))

(defn ci-gate?
  "CI runs everything unless MURMURATION=on: the full suite stays the merge
  gate."
  [env]
  (and (not (str/blank? (get env "CI")))
       (not= "on" (mode env))))

(defn one-line
  "A throwable or value as one trimmed line of text, runs of whitespace
  collapsed to one space."
  [t]
  (let [s (or (ex-message t) (str t))
        sb (StringBuilder.)]
    (dotimes [i (.length ^String s)]
      (let [c (.charAt ^String s i)]
        (if (Character/isWhitespace ^char c)
          (when (and (pos? (.length sb))
                     (not= \space (.charAt sb (dec (.length sb)))))
            (.append sb \space))
          (.append sb c))))
    (let [n (.length sb)]
      (if (and (pos? n) (= \space (.charAt sb (dec n))))
        (.substring sb 0 (dec n))
        (.toString sb)))))

(defn digest
  "A sha-256 of `value`, as 64 lowercase hex characters."
  [value]
  (let [d (java.security.MessageDigest/getInstance "SHA-256")
        bs (.digest d (.getBytes (pr-str value) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) bs))))

(defn classpath-entries
  "The entries of the running JVM's classpath, in order."
  []
  (enumeration-seq (StringTokenizer. (System/getProperty "java.class.path")
                                     File/pathSeparator)))

(defn decide
  "What runs, whether the result may be recorded, and which state that record
  holds. Pure.
    :named?     the user named the tests to run: everything runs, nothing recorded
    :narrowed?  an option narrowed the run: the plan is applied, nothing recorded
    :candidates namespaces (symbols) the runner would run, before murmuration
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
  [{:keys [named? narrowed? candidates plan recorded baseline state failure env]}]
  (let [candidates (vec (sort (distinct candidates)))
        total (count candidates)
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

      named?
      {:mode :all :delegate? true :run candidates :skip [] :record? false
       :state nil
       :lines ["murmuration: the tests you named, nothing left out"]}

      failure
      {:mode :all :delegate? false :run candidates :skip [] :record? false
       :state nil
       :lines [(all-line (str "murmuration failed, running everything: " failure))]}

      (nil? baseline)
      {:mode :all :delegate? false :run candidates :skip []
       :record? (and (not narrowed?) (some? state))
       :state (when-not narrowed? state)
       :lines [(all-line (if recorded
                           (str "the recorded baseline no longer applies ("
                                (str/join ", " (map name (baseline/differing-keys recorded state)))
                                ")")
                           "no baseline recorded yet"))]}

      :else
      (let [skipped (set (:skip plan))
            run-set (vec (remove skipped candidates))]
        {:mode :select
         :delegate? false
         :run run-set
         :skip (vec (filter skipped candidates))
         :record? (and (not narrowed?) (some? state))
         :state (when-not narrowed? state)
         :lines
         (if (:all? plan)
           [(all-line (str "everything runs: " (:all? plan)
                           (when (seq (:because plan))
                             (str " " (str/join ", " (distinct (:because plan)))))))]
           [(str "murmuration: " (count run-set) " of " total
                 " test namespaces, " (count (filter skipped candidates))
                 " not reached by the change since the last green run")])}))))

(defn plan-for
  "The decision for a run in `root` whose runner would run `candidates`
  (namespaces, symbols).
    :named?        the user named tests: everything runs, nothing recorded
    :narrowed?     the run is narrowed: the plan applies, nothing recorded
    :runner-state  map merged into the state of the project (the runner's own
                   parts that decide what runs); empty when none
    :classpath     classpath entries of the test run; the running JVM's when
                   absent
    :env           the environment map
  The state of the project is computed here, before any test runs, and travels
  on the decision's :state so a run records exactly what it tested. A failure
  carries no state, so nothing is recorded."
  [{:keys [root candidates named? narrowed? env runner-state classpath]}]
  (let [entries (or classpath (classpath-entries))
        base-decide {:named? named? :narrowed? narrowed? :candidates candidates
                     :env env}]
    (if (or (off? env) (ci-gate? env) named?)
      (decide base-decide)
      (try
        (let [state (merge (baseline/state root {} entries) (or runner-state {}))
              recorded (baseline/load root)
              usable (when (baseline/usable? recorded state) recorded)]
          (if usable
            (decide (assoc base-decide
                           :recorded recorded :baseline usable :state state
                           :plan (run/plan {:root root
                                            :since (:tree usable)
                                            :tree (:tree state)
                                            :classpath entries})))
            (decide (assoc base-decide
                           :recorded recorded :baseline nil :state state))))
        (catch Throwable t
          (decide (assoc base-decide :failure (if-let [cause (outcome/cause-in t)]
                                                (outcome/reason cause)
                                                (one-line t)))))))))

(defn record!
  "Record the decision's state as the last green state of the project in
  `root`, when the decision allows it. A failure to record is one line."
  [root decision]
  (when (and (:record? decision) (some? (:state decision)))
    (try
      (baseline/save! root (:state decision))
      (catch Throwable t
        (println "murmuration: the baseline could not be recorded:" (one-line t))))))
