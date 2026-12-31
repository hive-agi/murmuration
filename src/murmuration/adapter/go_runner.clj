(ns murmuration.adapter.go-runner
  "Runs the selected tests of a Go module with go test -json and says what each
  of them did. Packages share a go test call where they can, so that go tests
  them side by side as it does for ./...; what a package reported is told from
  the events that carry its name."
  (:require [cheshire.core :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [murmuration.adapter.go-build :as build]
            [murmuration.adapter.go-cause :as go-cause]
            [murmuration.outcome :as outcome]))

(defn- split-test-name
  "A test name symbol as [package test-name]. A Go test name is a printed
  symbol \"<import path>.<TestName>\": the last dot splits it."
  [sym]
  (let [s (str sym)
        i (str/last-index-of s ".")]
    (if (and i (pos? i))
      [(subs s 0 i) (subs s (inc i))]
      [s s])))

(defn- by-package
  "Test name symbols as package -> set of test names."
  [names]
  (reduce (fn [acc [pkg t]] (update acc pkg (fnil conj #{}) t)) {} (map split-test-name names)))

;; ---------------------------------------------------------------- the calls

(def ^:private most-bytes
  "The most names, of tests and of packages, in one go test call: Linux takes
  128 KiB in one argument, Windows 32 KiB in a whole command line."
  (if build/windows? 24000 100000))

(defn- bytes-of [names]
  (transduce (map #(inc (count (.getBytes ^String % "UTF-8")))) + 0 names))

(defn- in-parts
  "`tests` in groups whose names fit into one -run pattern."
  [tests]
  (loop [[t & more] (sort tests) size 0 part [] parts []]
    (if (nil? t)
      (cond-> parts (seq part) (conj part))
      (let [n (bytes-of [t])]
        (if (and (seq part) (> (+ size n) most-bytes))
          (recur more n [t] (conj parts part))
          (recur more (+ size n) (conj part t) parts))))))

(defn- may-join?
  "May the tests `part` of the package `pkg` stand in a call? go test looks for
  the names of a call in each of its packages, so none of them may be a test that
  is not selected there."
  [skipped {:keys [tests packages size]} [pkg part]]
  (and (not (contains? packages pkg))
       (<= (+ size (bytes-of [pkg]) (bytes-of part)) most-bytes)
       (not-any? (get skipped pkg #{}) tests)
       (not-any? (fn [p] (some (get skipped p #{}) part)) (keys packages))))

(defn- join [{:keys [tests packages size]} [pkg part]]
  {:tests (into tests part)
   :packages (assoc packages pkg part)
   :size (+ size (bytes-of [pkg]) (bytes-of part))})

(defn- calls
  "The go test calls for `selected` (package -> tests), each a sorted map
  package -> tests: as few as the names allow, one for each package when
  `alone?`. `skipped` are the tests that must not run, by package."
  [selected skipped alone?]
  (let [none {:tests #{} :packages (sorted-map) :size 0}]
    (map :packages
         (reduce (fn [found part]
                   (let [i (when-not alone?
                             (first (keep-indexed (fn [i call] (when (may-join? skipped call part) i)) found)))]
                     (if i (update found i join part) (conj found (join none part)))))
                 []
                 (for [[pkg tests] (sort-by key selected), part (in-parts tests)] [pkg part])))))

(defn- run-pattern
  "The anchored -run pattern of `tests`: ^(TestA|TestB)$."
  [tests]
  (str "^(" (str/join "|" (sort (distinct tests))) ")$"))

(defn- go-test
  "One go test call in `root` for `packages` (package -> tests). -count=1 keeps go
  from answering with an older result: a test is selected because something
  changed that go may not see. The packages stand before the project's flags,
  since go test ends its package list at the first flag it does not know."
  [{:keys [root settings]} packages]
  (let [argv (concat ["go" "test" "-json" "-count=1"] (build/tag-args (:tags settings))
                     ["-run" (run-pattern (mapcat val packages))] (keys packages) (:go-flags settings))]
    (try
      (apply shell/sh (concat argv [:dir (str root)]))
      (catch Exception e
        {:exit 1 :out "" :err (str "murmuration: go test could not be run: " (build/one-line e) "\n")}))))

;; --------------------------------------------------------- what go test said

(defn- event-of
  "The event a line of go test -json holds, or nil when it holds none."
  [line]
  (let [event (try (json/parse-string line true) (catch Exception _ nil))]
    (when (map? event) event)))

(defn- read-lines
  "The lines of go test -json as [line event], the event nil when there is none."
  [text]
  (mapv (juxt identity event-of) (when (seq text) (str/split-lines text))))

(defn- pass-through
  "Print what go test wrote: the text its events carry and every line that is no
  event to stdout, its errors to stderr. go mixes the lines of packages that run
  side by side; they are printed package by package, the first to end first."
  [lines err several?]
  (let [owner (fn [[_ [_ event]]] (when several? (or (:Package event) (:ImportPath event))))]
    (doseq [group (sort-by (comp first peek) (vals (group-by owner (map-indexed vector lines))))
            [_ [line event]] group]
      (if event
        (print (or (:Output event) ""))
        (println line))))
  (flush)
  (when (seq err)
    (binding [*out* *err*] (print err) (flush))))

(defn- top-level-name
  "The name of a top-level test from a -json Test field: a subtest
  \"TestA/sub\" belongs to TestA."
  [t]
  (when (string? t)
    (let [i (str/index-of t "/")]
      (if i (subs t 0 i) t))))

(defn outcome
  "What go test -json reported for the package `pkg`: {:ran #{top-level names}
  :skipped #{names} :failed #{names} :red? bool} from its events. A test \"ran\"
  when it carries a pass, fail or skip event of its own; a test that only
  reported run did not finish (a panic ended the binary, or the test was
  dropped), whatever its subtests say. A test counts as skipped or failed when
  it or one of its subtests did. The events of another package name no test
  here, but any fail event makes the call red. The JSON keys keep their Go
  names (:Action, :Package, :Test)."
  [pkg events]
  (reduce (fn [acc {:keys [Action Package Test]}]
            (let [n (when (= pkg Package) (top-level-name Test))]
              (cond-> acc
                (= "fail" Action) (assoc :red? true)
                (and n (= n Test) (contains? #{"pass" "fail" "skip"} Action)) (update :ran conj n)
                (and n (= "skip" Action)) (update :skipped conj n)
                (and n (= "fail" Action)) (update :failed conj n))))
          {:ran #{} :skipped #{} :failed #{} :red? false}
          events))

(defn- built?
  "Did go build the tests of `pkg`, whose events are `own`, so that it failed by
  itself? A go before 1.24 says only in a line of text that it did not."
  [pkg own]
  (let [not-built (re-pattern (str "FAIL\t" (java.util.regex.Pattern/quote pkg) " \\[(?:build|setup) failed\\]\\s*"))]
    (and (boolean (some #(= "fail" (:Action %)) own))
         (not-any? #(or (:FailedBuild %) (re-matches not-built (str (:Output %)))) own))))

(defn- blocks
  "The lines of `text` that are not blank, in groups: each \"# <package>\" begins
  a new one."
  [text]
  (reduce (fn [found line]
            (if (or (empty? found) (go-cause/package-header? line))
              (conj found [line])
              (conj (pop found) (conj (peek found) line))))
          []
          (remove str/blank? (str/split-lines (str text)))))

(defn- why-not-run
  "Why no test of `pkg`, whose events are `own`, ran in a call that said `events`
  and `err`: {:causes [cause] :failed? bool :said [line]}. What go names as the
  failed build of the package counts, and what no package claims, unless the
  package was built. An error in the source makes it failed, whatever else is
  missing, and so does a failed build that go names and nobody here knows."
  [root pkg several? events own err]
  (when-not (and several? (built? pkg own))
    (let [failed-builds #(set (keep :FailedBuild %))
          [named claimed] (map failed-builds [own events])
          output (filter #(= "build-output" (:Action %)) events)
          said (fn [whose?]
                 (for [path (distinct (map :ImportPath output)) :when (whose? path)
                       block (blocks (str/join (map :Output (filter #(= path (:ImportPath %)) output))))]
                   block))
          judge (fn [found] (map #(assoc (go-cause/findings root (str/join "\n" %)) :lines %) found))
          mine (judge (said #(contains? named %)))
          judged (concat mine (judge (concat (said #(not (contains? claimed %))) (blocks err))))
          causes (vec (distinct (mapcat :causes judged)))
          broken (or (seq (filter :broken? judged))
                     (when (every? (comp empty? :causes) mine) (seq mine)))]
      {:causes causes
       :failed? (boolean (or broken (empty? causes)))
       :said (mapcat :lines (or broken (when (empty? causes) judged)))})))

(defn- run-call
  "Run `packages` (package -> tests) in one call and compare them with what go
  test reports as run: for each package {:exit n :red? bool :pkg pkg :missing
  [names] :skipped [names] :failed [names]}, the names with their package. The
  exit code of the call counts for a package, unless go says that this one passed
  and another did not. When no test of a package ran at all, :causes are what go
  says is missing, :said its lines about any other error, and :stopped? is true
  when there is no other error."
  [seam packages]
  (let [{:keys [exit out err]} (go-test seam packages)
        several? (some? (next packages))
        lines (read-lines out)
        _ (pass-through lines err several?)
        events (keep second lines)
        by-owner (group-by #(when (contains? packages (:Package %)) (:Package %)) events)
        found (for [[pkg tests] packages
                    :let [own (get by-owner pkg)
                          reported (outcome pkg (concat own (get by-owner nil)))]]
                (assoc reported :pkg pkg :tests tests :own own
                       :passed? (and (not (:red? reported))
                                     (some #(and (nil? (:Test %)) (contains? #{"pass" "skip"} (:Action %))) own))))
        blamed? (not-every? :passed? found)]
    (vec (for [{:keys [pkg tests own ran skipped failed red? passed?]} found
               :let [full (partial map #(str pkg "." %))
                     exit (if (and passed? blamed?) 0 exit)
                     {:keys [causes failed? said]} (when (and (empty? ran) (not (zero? exit)))
                                                     (why-not-run (:root seam) pkg several? events own err))]]
           {:exit exit :red? red? :pkg pkg
            :causes causes :said said :stopped? (boolean (and (seq causes) (not failed?)))
            :missing (full (remove ran tests)) :skipped (full skipped) :failed (full failed)}))))

;; -------------------------------------------------------------- the whole run

(defn- only-compiled
  "The names of the plan that go test compiles and never runs: examples without
  an Output comment. A name that the package and its external test package both
  have is one only when that holds for both."
  [plan]
  (set (for [[nm entries] (group-by (comp str :ns) (:run plan))
             :when (every? :only-compiled? entries)]
         nm)))

(def ^:private most-lines
  "How many lines of go are repeated below a sentence of murmuration."
  10)

(defn- quoted
  "The first lines of `said`, indented, for below a sentence."
  [said]
  (let [said (distinct said)
        more (- (count said) most-lines)]
    (concat (map #(str "  " %) (take most-lines said))
            (when (pos? more) [(str "  (" more " more above)")]))))

(defn run-tests
  "Run the selected test functions `names` (symbols \"<import path>.<Test>\")
  with go test -json -count=1 -tags <tags> -run '^(TestA|TestB)$' <packages>
  <go-flags> in `root`. Packages share a call, unless a name of one is a test of
  the other that the plan skips, the names do not fit into one pattern, or a flag
  is for one package only. A package with no selected test is not called at all;
  nothing is called with an empty -run pattern. What go test says is printed as it
  reads without -json.

  A selected test that go test does not report as run (pass, fail or skip) is
  an error naming it, except one that the plan marks :only-compiled?. A test or
  a package that go test reports as failed makes the run fail, also when a
  TestMain left with exit code 0. Tests that go could not start because something
  is missing are named by that cause instead; the outcome is then :not-run,
  unless another test failed. Returns {:ok? bool :outcome keyword :missing [name]
  :skipped [name] :failed [name] :error string-or-nil}."
  [{:keys [names plan settings] :as seam}]
  (let [results (vec (mapcat #(run-call seam %)
                             (calls (by-package names) (by-package (:skip plan))
                                    (build/for-one-package? (:go-flags settings)))))
        all (fn [k rs] (vec (sort (distinct (mapcat k rs)))))
        {stopped true others false} (group-by :stopped? results)
        not-missing (only-compiled plan)
        missing (vec (remove not-missing (all :missing others)))
        left-out (vec (remove not-missing (all :missing stopped)))
        failed? (boolean (or (seq missing)
                             (some #(or (:red? %) (not (zero? (:exit %)))) others)))
        hidden (filter #(and (:red? %) (zero? (:exit %))) others)
        total (count (distinct names))
        what (cond
               (empty? stopped) "another package could not be compiled"
               (empty? left-out) "an example could not be compiled"
               (< (count left-out) total) (str (count left-out) " of " total " selected tests not run"))
        errors (cond-> []
                 (seq missing)
                 (into (cons (str "murmuration: go test did not run the selected test"
                                  (when (> (count missing) 1) "s")
                                  ": " (str/join ", " missing))
                             (quoted (mapcat :said others))))
                 (seq hidden)
                 (conj (str "murmuration: failed, although go test left with exit code 0: "
                            (str/join ", " (mapcat #(or (seq (sort (:failed %))) [(:pkg %)]) hidden))))
                 true
                 (into (outcome/lines (map #(cond-> % what (assoc :what what))
                                           (mapcat :causes (concat stopped others))))))]
    (binding [*out* *err*]
      (run! println errors)
      (flush))
    {:ok? (not (or failed? (seq stopped)))
     :outcome (cond failed? :failed (seq stopped) :not-run :else :green)
     :missing (vec (sort (concat missing left-out)))
     :skipped (all :skipped results)
     :failed (all :failed results)
     :error (when (seq errors) (str/join "\n" errors))}))
