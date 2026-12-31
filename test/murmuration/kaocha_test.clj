(ns murmuration.kaocha-test
  "murmuration.adapter.kaocha: kaocha's own plugin hooks, run through kaocha.api
  in this JVM on copies of examples/shop whose namespaces carry a per-copy
  prefix so each copy loads independently."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.spec.alpha :as spec]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kaocha.api :as api]
            [kaocha.classpath :as kcp]
            [kaocha.config :as kconfig]
            [kaocha.hierarchy :as hierarchy]
            [kaocha.plugin :as plugin]
            [kaocha.result :as result]
            [kaocha.testable :as testable]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.kaocha :as mur-kaocha])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

;; ---------------------------------------------------------- another test type

(spec/def ::plain-suite (spec/keys :req [:kaocha.testable/type :kaocha.testable/id]))
(spec/def ::plain (spec/keys :req [:kaocha.testable/type :kaocha.testable/id]))

(hierarchy/derive! ::plain-suite :kaocha.testable.type/suite)
(hierarchy/derive! ::plain :kaocha.testable.type/leaf)

(defmethod testable/-load ::plain-suite [suite]
  (assoc suite :kaocha.test-plan/tests
         [{:kaocha.testable/type ::plain
           :kaocha.testable/id :plain-leaf
           :kaocha.testable/desc "a plain leaf"}]))

(defmethod testable/-run ::plain-suite [suite plan]
  (assoc suite :kaocha.result/tests
         (testable/run-testables (:kaocha.test-plan/tests suite) plan)))

(defmethod testable/-run ::plain [leaf _]
  (assoc leaf :kaocha.result/count 1 :kaocha.result/pass 1))

;; ------------------------------------------------------- another plugin drops

(def drop-greeting? (atom false))

(defn- drop-greeting [plan]
  (if-not @drop-greeting?
    plan
    (update plan :kaocha.test-plan/tests
            (fn [tests]
              (mapv (fn walk [t]
                      (if (and (= :kaocha.type/ns (:kaocha.testable/type t))
                               (some-> (:kaocha.ns/name t) name (str/ends-with? "greeting-test")))
                        (assoc t :kaocha.testable/skip true)
                        (if-let [cs (:kaocha.test-plan/tests t)]
                          (assoc t :kaocha.test-plan/tests (mapv walk cs))
                          t)))
                    tests)))))

(defmethod plugin/-register :murmuration.kaocha-test/dropper [_ plugins]
  (conj plugins {:kaocha.plugin/id :murmuration.kaocha-test/dropper
                 :kaocha.hooks/post-load drop-greeting}))

;; ------------------------------------------------------------------ copies

(def shop (io/file "examples/shop"))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- shop-files-renamed
  "examples/shop as {relative path -> text}, with the shop namespace and
  directory renamed to `prefix`."
  [prefix]
  (let [root (.toPath shop)
        p (name prefix)]
    (into {}
          (for [^java.io.File f (file-seq shop)
                :let [rel (str (.relativize root (.toPath f)))]
                :when (and (.isFile f)
                           (or (str/starts-with? rel "src/")
                               (str/starts-with? rel "test/")
                               (contains? #{"deps.edn" "murmuration.edn"} rel)))]
            [(str/replace rel "/shop/" (str "/" p "/"))
             (str/replace (slurp f) #"shop([./])" (str p "$1"))]))))

(defn- tests-edn
  [root {:keys [profile? extra-suite? focus-meta? extra-plugins]}]
  (let [patterns (if profile?
                   "#profile {:default [\"-test$\"] :ci [\"-test$\"] :other [\"-test$\" \"never$\"]}"
                   "[\"-test$\"]")
        extra (when extra-suite?
                (str "                {:kaocha.testable/type :murmuration.kaocha-test/plain-suite\n"
                     "                 :kaocha.testable/id :plain}\n"))
        plugins (concat [:kaocha.plugin/filter] extra-plugins [:murmuration.adapter.kaocha/plugin])]
    (str "{:kaocha/tests [{:kaocha.testable/type :kaocha.type/clojure.test\n"
         "                 :kaocha.testable/id :unit\n"
         "                 :kaocha/ns-patterns " patterns "\n"
         "                 :kaocha/source-paths [\"" (str root "/src") "\"]\n"
         "                 :kaocha/test-paths [\"" (str root "/test") "\"]}\n"
         extra
         "               ]\n"
         " :kaocha/plugins [" (str/join " " (map pr-str plugins)) "]\n"
         (when focus-meta?
           " :kaocha.filter/focus-meta [:focus]\n")
         "}\n")))

(defn- shop-copy!
  "A temporary git repository holding a renamed copy of examples/shop with a
  tests.edn; returns {:root root :files files :prefix prefix}."
  [prefix & {:as opts}]
  (let [root (.toFile (Files/createTempDirectory "murmuration-kaocha"
                                                 (make-array FileAttribute 0)))
        files (shop-files-renamed prefix)]
    (doseq [[p text] files :let [f (io/file root p)]]
      (io/make-parents f)
      (spit f text))
    (spit (io/file root "tests.edn") (tests-edn root opts))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "shop")
    (kcp/add-classpath (io/file root "src"))
    (kcp/add-classpath (io/file root "test"))
    {:root root :files files :prefix prefix}))

(defn- config-for
  [root {:keys [env cli args profile watch?]}]
  (-> (kconfig/load-config (io/file root "tests.edn")
                           (cond-> {} profile (assoc :profile profile)))
      (kconfig/merge-config (kconfig/normalize {:kaocha/reporter '[kaocha.report/dots]
                                                :kaocha/color? false}))
      (kconfig/apply-cli cli args)
      (cond-> watch? (assoc :kaocha/watch? true))
      (assoc :murmuration/root (str root)
             :murmuration/env (or env {}))
      (kconfig/validate!)))

(defn- ns-ran
  "The clojure.test namespaces the result ran, by id."
  [res]
  (into #{}
        (for [suite (:kaocha.result/tests res)
              :when (= :kaocha.type/clojure.test (:kaocha.testable/type suite))
              ns-t (:kaocha.result/tests suite)
              :when (not (:kaocha.testable/skip ns-t))]
          (:kaocha.testable/id ns-t))))

(defn- run-kaocha
  [root & {:as opts}]
  (let [cfg (config-for root opts)
        sw (java.io.StringWriter.)]
    (try
      (let [res (binding [*out* sw *err* sw
                          clojure.test/*report-counters* nil]
                  (api/run cfg))
            totals (result/totals (:kaocha.result/tests res))]
        {:exit (min (+ (:kaocha.result/error totals) (:kaocha.result/fail totals)) 255)
         :out (str sw)
         :totals totals
         :ran (ns-ran res)
         :result res})
      (catch Exception e
        (let [d (ex-data e)]
          (if (:kaocha/early-exit d)
            {:exit (:kaocha/early-exit d) :out (str sw) :ran #{} :totals {}}
            (throw e)))))))

(defn- edit! [{:keys [root files prefix]} path from to]
  (let [path (str/replace path "/shop/" (str "/" (name prefix) "/"))]
    (is (str/includes? (files path) from) "the edit applies")
    (spit (io/file root path) (str/replace (files path) from to))))

(defn- edit-green!
  "Change the greeting and its test together, so the change reaches only
  greeting-test and the run stays green."
  [p]
  (edit! p "src/shop/greeting.clj" "Welcome, " "Hello, ")
  (edit! p "test/shop/greeting_test.clj" "Welcome, " "Hello, "))

(defn- ids [p nses]
  (set (map #(keyword (str (name p) "." (name %))) nses)))

;; -------------------------------------------------------------------- rules

(deftest first-run-records-and-no-edit-skips-all
  (let [p (shop-copy! :k1)
        root (:root p)
        baseline-file (baseline/record-file root)
        all (ids (:prefix p) '[cart-test greeting-test price-test shipping-test])]
    (testing "the config's decision travels on the test plan"
      (let [cfg (config-for root {})
            chain (plugin/load-all (:kaocha/plugins cfg))
            plan (plugin/with-plugins chain (api/test-plan cfg))]
        (is (some? (:murmuration/decision plan)))))
    (testing "the first run runs everything and records"
      (is (.isFile (io/file root "tests.edn")))
      (let [{:keys [exit out ran totals result]} (run-kaocha root)]
        (is (= 0 exit))
        (is (= all ran))
        (is (re-find #"murmuration: all 4 test namespaces, no baseline recorded yet" out))
        (is (= 0 (:kaocha.result/fail totals)))
        (is (= 0 (:kaocha.result/error totals)))
        (is (some? (:murmuration/decision result)))
        (is (= :all (:mode (:murmuration/decision result)))))
      (let [rec (baseline/load root)]
        (is (some? rec))
        (is (re-matches #"[0-9a-f]{64}" (:runner rec)))
        (is (= (baseline/current-tree root) (:tree rec)))))
    (testing "no edit skips all, exits 0, and the old record stays valid"
      (let [before (slurp baseline-file)
            {:keys [exit out ran]} (run-kaocha root)]
        (is (= 0 exit))
        (is (= #{} ran))
        (is (re-find #"murmuration: 0 of 4 test namespaces, 4 not reached" out))
        (is (= before (slurp baseline-file)))))))

(deftest an-edit-runs-only-what-it-reaches
  (let [p (shop-copy! :k2)
        root (:root p)
        baseline-file (baseline/record-file root)]
    (run-kaocha root)
    (edit-green! p)
    (let [{:keys [exit out ran]} (run-kaocha root)]
      (is (= 0 exit))
      (is (= (ids (:prefix p) '[greeting-test]) ran))
      (is (re-find #"murmuration: 1 of 4 test namespaces, 3 not reached" out))
      (is (.isFile (io/file baseline-file)))
      (is (= (baseline/current-tree root) (:tree (baseline/load root)))
          "the green run records the new tree"))
    (testing "the next run with the same edit skips all"
      (let [{:keys [exit out ran]} (run-kaocha root)]
        (is (= 0 exit))
        (is (= #{} ran))
        (is (re-find #"murmuration: 0 of 4 test namespaces" out))))))

(deftest focus-runs-a-skipped-namespace-and-records-nothing
  (let [p (shop-copy! :k3)
        root (:root p)
        baseline-file (baseline/record-file root)]
    (run-kaocha root)
    (let [before (slurp baseline-file)
          {:keys [exit out ran]} (run-kaocha root :cli {:focus [(keyword (str (name (:prefix p)) ".shipping-test"))]})]
      (is (= 0 exit))
      (is (= (ids (:prefix p) '[shipping-test]) ran))
      (is (re-find #"murmuration: the tests you named, nothing left out" out))
      (is (= before (slurp baseline-file)) "a focused run records nothing"))))

(deftest skip-on-the-command-line-records-nothing
  (let [p (shop-copy! :k4)
        root (:root p)
        baseline-file (baseline/record-file root)]
    (run-kaocha root)
    (edit! p "src/shop/price.clj" "110" "120")
    (let [before (slurp baseline-file)
          {:keys [exit out ran]} (run-kaocha root :cli {:skip [(keyword (str (name (:prefix p)) ".cart-test"))]})]
      (is (= 0 exit))
      (is (= (ids (:prefix p) '[price-test]) ran))
      (is (re-find #"murmuration: 2 of 4 test namespaces" out)
          "the plan applies; the command-line skip narrows further")
      (is (= before (slurp baseline-file)) "a --skip run records nothing"))))

(deftest a-failing-run-records-nothing
  (let [p (shop-copy! :k5)
        root (:root p)
        baseline-file (baseline/record-file root)
        prefix (name (:prefix p))]
    (run-kaocha root)
    (spit (io/file root (str "test/" prefix "/fail_test.clj"))
          (str "(ns " prefix ".fail-test (:require [clojure.test :refer [deftest is]]))\n"
               "(deftest nope (is (= 1 2)))\n"))
    (let [before (slurp baseline-file)
          {:keys [exit ran totals]} (run-kaocha root)]
      (is (= 1 exit))
      (is (contains? ran (keyword (str prefix ".fail-test"))))
      (is (= 1 (:kaocha.result/fail totals)))
      (is (= before (slurp baseline-file)) "nothing recorded on a failing run"))
    (io/delete-file (io/file root (str "test/" prefix "/fail_test.clj")) true)))

(deftest a-load-error-is-reported-and-fails
  (let [p (shop-copy! :k6)
        root (:root p)
        baseline-file (baseline/record-file root)
        prefix (name (:prefix p))]
    (run-kaocha root)
    (spit (io/file root (str "test/" prefix "/broken_test.clj"))
          (str "(ns " prefix ".broken-test\n(defn f [\n"))
    (let [before (slurp baseline-file)
          {:keys [exit totals]} (run-kaocha root)]
      (is (= 1 exit))
      (is (pos? (+ (:kaocha.result/error totals 0) (:kaocha.result/fail totals 0)))
          "a load error is reported and fails the run")
      (is (= before (slurp baseline-file))))
    (io/delete-file (io/file root (str "test/" prefix "/broken_test.clj")) true)))

(deftest a-namespace-of-the-project-that-is-gone-is-no-missing-dependency
  (let [p (shop-copy! :k11)
        root (:root p)
        prefix (name (:prefix p))]
    (spit (io/file root (str "test/" prefix "/needs_test.clj"))
          (str "(ns " prefix ".needs-test (:require [" prefix ".renamed :as r]))\n"))
    (let [{:keys [exit out]} (run-kaocha root)]
      (is (= 1 exit))
      (is (not (str/includes? out "a dependency of the project is missing"))))))

(deftest a-missing-dependency-is-named
  (let [p (shop-copy! :k10)
        root (:root p)
        prefix (name (:prefix p))]
    (spit (io/file root (str "test/" prefix "/needs_test.clj"))
          (str "(ns " prefix ".needs-test (:require [no.such-lib :as l] [clojure.test :refer [deftest is]]))\n"))
    (let [{:keys [exit out]} (run-kaocha root)]
      (is (= 1 exit) "the exit code is kaocha's own")
      (is (str/includes? out "murmuration: 1 test namespace not run, a dependency of the project is missing: the namespace no.such-lib is not on the classpath"))
      (is (nil? (baseline/load root))))))

(defn- break-halfway!
  "Add to the copy `p` the test namespaces a-test, which names half-test with
  :as-alias and catches its error, and half-test, whose load ends at `broken`
  between two tests."
  [p broken]
  (let [prefix (name (:prefix p))
        put! (fn [file text] (spit (io/file (:root p) (str "test/" prefix "/" file)) text))]
    (put! "a_test.clj"
          (str "(ns " prefix ".a-test (:require [clojure.test :refer [deftest is]] [" prefix ".half-test :as-alias h]))\n"
               "(def ok? (try (require '" prefix ".half-test) true (catch Throwable _ false)))\n(deftest t (is true))\n"))
    (put! "half_test.clj"
          (str "(ns " prefix ".half-test (:require [clojure.test :refer [deftest is]]))\n"
               "(deftest t (is true))\n" broken "\n(deftest u (is false))\n"))))

(deftest a-test-namespace-that-loaded-only-in-part-is-not-green
  (let [original load]
    (doseq [[prefix broken said] [[:kb1 "(def x undefined-name)" "undefined-name"]
                                  [:kb2 "(require 'no.such-lib)" "murmuration: 1 test namespace not run, a dependency of the project is missing: the namespace no.such-lib is not on the classpath"]]
            recorded? [false true]]
      (testing (str broken (when recorded? ", after a green run"))
        (let [p (shop-copy! (keyword (str (name prefix) (when recorded? "r"))))
              root (:root p)
              file (baseline/record-file root)
              _ (when recorded? (run-kaocha root))
              before (when recorded? (slurp file))
              _ (break-halfway! p broken)
              {:keys [exit out ran result]} (run-kaocha root)
              errors (keep :kaocha.testable/load-error (mapcat :kaocha.result/tests (:kaocha.result/tests result)))]
          (is (= 1 exit) out)
          (is (= 1 (count errors)))
          (is (str/includes? (str out (some-> (first errors) Throwable->map :cause)) said) out)
          (is (contains? ran (keyword (str (name (:prefix p)) ".half-test"))) "it is reported, not skipped")
          (if recorded?
            (is (= before (slurp file)) "the old record stays as it was")
            (is (nil? (baseline/load root)) "nothing is recorded")))))
    (is (identical? original load) "load is the one of Clojure again")))

(deftest a-test-namespace-that-another-one-loads-by-its-file-is-not-green
  (let [p (shop-copy! :kb4)
        root (:root p)]
    (break-halfway! p "(def x undefined-name)")
    (spit (io/file root "test/kb4/a_test.clj")
          "(ns kb4.a-test (:require [clojure.test :refer [deftest is]]))\n(try (load \"half_test\") (catch Throwable _ nil))\n(deftest t (is true))\n")
    (let [{:keys [exit out]} (run-kaocha root)]
      (is (= 1 exit) out)
      (is (nil? (baseline/load root)) "nothing is recorded"))))

(deftest a-test-namespace-that-is-only-named-by-an-alias-stays-green
  (let [p (shop-copy! :kb3)
        root (:root p)]
    (break-halfway! p "")
    (spit (io/file root "test/kb3/half_test.clj")
          "(ns kb3.half-test (:require [clojure.test :refer [deftest is]]))\n(def lib? (try (require 'no.such-lib) true (catch Throwable _ false)))\n(deftest t (is true))\n")
    (is (= 0 (:exit (run-kaocha root))))
    (is (some? (baseline/load root)))))

(deftest load-comes-back-when-kaocha-throws-between-the-hooks
  (let [original load
        plan {:murmuration/decision {}}]
    (with-out-str
      (dotimes [_ 2] (mur-kaocha/plugin-pre-load-hook {:murmuration/root "/nowhere" :murmuration/env {}}))
      (is (not (identical? original load)))
      (is (= plan (mur-kaocha/plugin-post-load-hook plan))))
    (is (identical? original load))
    (testing "a post-load of its own changes nothing"
      (is (= plan (mur-kaocha/plugin-post-load-hook plan)))
      (is (identical? original load)))))

(deftest another-test-type-is-not-skipped
  (let [p (shop-copy! :k7 :extra-suite? true)
        root (:root p)]
    (let [first-run (run-kaocha root)]
      (is (= 0 (:exit first-run)))
      (is (= 6 (:kaocha.result/count (:totals first-run)))) "the custom leaf ran too")
    (let [{:keys [exit out ran totals]} (run-kaocha root)]
      (is (= 0 exit))
      (is (= #{} ran))
      (is (re-find #"murmuration: 0 of 4 test namespaces" out))
      (is (= 1 (:kaocha.result/count totals)) "the other suite type still ran")
      (is (= 1 (:kaocha.result/pass totals))))))

(deftest env-gates-and-another-profile
  (let [p (shop-copy! :k8 :profile? true)
        root (:root p)
        baseline-file (baseline/record-file root)
        all (ids (:prefix p) '[cart-test greeting-test price-test shipping-test])]
    (run-kaocha root)
    (testing "MURMURATION=off runs everything and records nothing"
      (let [before (slurp baseline-file)
            {:keys [exit out ran]} (run-kaocha root :env {"MURMURATION" "off"})]
        (is (= 0 exit))
        (is (= all ran))
        (is (re-find #"murmuration: all 4 test namespaces, MURMURATION=off" out))
        (is (= before (slurp baseline-file)))))
    (testing "CI runs everything unless MURMURATION=on"
      (let [before (slurp baseline-file)
            {:keys [exit out ran]} (run-kaocha root :env {"CI" "true"})]
        (is (= 0 exit))
        (is (= all ran))
        (is (re-find #"murmuration: all 4 test namespaces, CI" out))
        (is (= before (slurp baseline-file))))
      (let [{:keys [exit out ran]} (run-kaocha root :env {"CI" "true" "MURMURATION" "on"})]
        (is (= 0 exit))
        (is (= #{} ran))
        (is (re-find #"murmuration: 0 of 4 test namespaces" out))))
    (testing "watch mode steps aside"
      (let [before (slurp baseline-file)
            {:keys [exit out ran]} (run-kaocha root :watch? true)]
        (is (= 0 exit))
        (is (= all ran))
        (is (re-find #"murmuration: all 4 test namespaces, watch mode" out))
        (is (= before (slurp baseline-file)))))
    (testing "another profile runs everything"
      (let [{:keys [exit out ran]} (run-kaocha root :profile :other)]
        (is (= 0 exit))
        (is (= all ran))
        (is (re-find #"the recorded baseline no longer applies \(runner\)" out))))))

(deftest a-focus-meta-test-records-nothing
  (let [p (shop-copy! :ka1 :focus-meta? true)
        root (:root p)
        baseline-file (baseline/record-file root)
        prefix (name (:prefix p))]
    (run-kaocha root)
    (let [before (slurp baseline-file)]
      (spit (io/file root (str "test/" prefix "/focused_test.clj"))
            (str "(ns " prefix ".focused-test (:require [clojure.test :refer [deftest is]]))\n"
                 "(deftest ^:focus only-this-one (is true))\n"))
      (let [{:keys [exit out ran]} (run-kaocha root)]
        (is (= 0 exit))
        (is (= #{(keyword (str prefix ".focused-test"))} ran))
        (is (re-find #"murmuration: nothing recorded" out))
        (is (= before (slurp baseline-file))
            "a run narrowed by ^:focus records nothing"))
      (io/delete-file (io/file root (str "test/" prefix "/focused_test.clj")) true))))

(deftest a-plugin-that-drops-a-namespace-records-nothing
  (reset! drop-greeting? false)
  (let [p (shop-copy! :ka2 :extra-plugins [:murmuration.kaocha-test/dropper])
        root (:root p)
        baseline-file (baseline/record-file root)
        prefix (name (:prefix p))]
    (run-kaocha root)
    (spit (io/file root (str "test/" prefix "/extra_test.clj"))
          (str "(ns " prefix ".extra-test (:require [clojure.test :refer [deftest is]]))\n"
               "(deftest t (is true))\n"))
    (reset! drop-greeting? true)
    (edit-green! p)
    (let [before (slurp baseline-file)
          {:keys [exit out ran]} (run-kaocha root)]
      (is (= 0 exit))
      (is (= #{(keyword (str prefix ".extra-test"))} ran)
          "another plugin dropped the namespace the plan wanted")
      (is (re-find #"murmuration: nothing recorded" out))
      (is (= before (slurp baseline-file))
          "a namespace of the plan that did not run records nothing"))
    (reset! drop-greeting? false)
    (let [{:keys [exit ran]} (run-kaocha root)]
      (is (= 0 exit))
      (is (= (ids (:prefix p) '[greeting-test extra-test]) ran))
      (is (= (baseline/current-tree root) (:tree (baseline/load root)))))))

(deftest another-plugin-set-invalidates-the-record
  (let [p (shop-copy! :ka3)
        root (:root p)]
    (run-kaocha root)
    (run-kaocha root)
    (let [{:keys [exit out ran]} (run-kaocha root :cli {:plugin [:murmuration.kaocha-test/dropper]})]
      (is (= 0 exit))
      (is (= (ids (:prefix p) '[cart-test greeting-test price-test shipping-test]) ran))
      (is (re-find #"the recorded baseline no longer applies \(runner\)" out)))))

(deftest a-load-error-anywhere-records-nothing
  (let [p (shop-copy! :ka4)
        root (:root p)
        baseline-file (baseline/record-file root)
        post-run mur-kaocha/plugin-post-run-hook]
    (run-kaocha root)
    (let [before (slurp baseline-file)
          decision {:record? true :state (assoc (baseline/state root) :tree "x")}
          result {:murmuration/decision decision
                  :kaocha.result/tests
                  [{:kaocha.testable/type :kaocha.type/clojure.test
                    :kaocha.result/tests
                    [{:kaocha.testable/type :kaocha.type/ns
                      :kaocha.ns/name 'ka4.greeting-test
                      :kaocha.result/tests
                      [{:kaocha.testable/type :kaocha.type/var
                        :kaocha.testable/load-error (ex-info "boom" {})}]}]}]}]
      (with-out-str (post-run result))
      (is (= before (slurp baseline-file))
          "a load error at any depth is not green"))))

(deftest murmuration-failing-runs-everything
  (let [p (shop-copy! :k9)
        root (:root p)]
    (is (.renameTo (io/file root ".git") (io/file (str root) ".git-away")))
    (try
      (let [{:keys [exit out ran]} (run-kaocha root)]
        (is (= 0 exit))
        (is (= (ids (:prefix p) '[cart-test greeting-test price-test shipping-test]) ran))
        (is (re-find #"murmuration failed, running everything" out)))
      (finally (.renameTo (io/file (str root) ".git-away") (io/file root ".git"))))))
