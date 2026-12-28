(ns murmuration.kondo-exports-test
  "The clj-kondo configs that dependencies export, the whole way: a committed
  project, a classpath, an edit, the plan."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.run :as run])
  (:import (java.io StringWriter)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.zip ZipEntry ZipOutputStream)))

(defn- temp-dir []
  (.getCanonicalFile
   (.toFile (Files/createTempDirectory "murmuration-exports" (make-array FileAttribute 0)))))

(defn- write! [root files]
  (doseq [[path text] files :let [f (io/file root path)]]
    (io/make-parents f)
    (spit f text))
  root)

(defn- jar! [files]
  (let [f (io/file (temp-dir) "lib.jar")]
    (with-open [out (ZipOutputStream. (io/output-stream f))]
      (doseq [[path ^String text] files]
        (.putNextEntry out (ZipEntry. ^String path))
        (.write out (.getBytes text "UTF-8"))
        (.closeEntry out)))
    f))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(def project
  "lib.mac is a dependency: its macros are not in the project."
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]}}}"
   "src/a/core.clj" "(ns a.core)\n(defn f [x] (inc x))\n(defn h [x] (dec x))\n"
   "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
   "test/a/def_test.clj" "(ns a.def-test (:require [lib.mac :as m] [a.core :as c]))\n(m/defgen gen (c/f 1))\n"
   "test/a/let_test.clj" "(ns a.let-test (:require [lib.mac :as m] [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (m/with-it [y (c/h 1)] (is (= 0 y))))\n"
   "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})

(def edits
  {:f ["src/a/core.clj" "(inc x)" "(+ 1 x)"]
   :h ["src/a/core.clj" "(dec x)" "(- x 1)"]
   :elsewhere ["src/a/other.clj" "2" "(+ 1 1)"]})

(defn- planned
  "The plan after `edit` is made to the committed `files`, and what was said on
  the two outputs."
  [files classpath edit]
  (let [root (write! (temp-dir) files)
        [path from to] (edits edit)]
    (git! root "init" "-q")
    (git! root "add" "-f" ".")
    (git! root "commit" "-q" "-m" "first")
    (when edit (write! root {path (str/replace (files path) from to)}))
    (let [err (StringWriter.)
          out (StringWriter.)
          plan (binding [*err* err *out* out]
                 (run/plan {:root root :since "HEAD" :classpath (map str classpath)}))]
      {:root root :plan plan :err (str err) :out (str out)
       :runs (set (map (comp str :ns) (:run plan)))})))

(defn- runs [files classpath edit] (:runs (planned files classpath edit)))

(def home "clj-kondo.exports/lib/mac/")

(def hooks
  "(ns hooks.mac (:require [clj-kondo.hooks-api :as api]))
(defn with-it [{:keys [node]}]
  (let [[_ binding & body] (:children node)]
    {:node (api/list-node (list* (api/token-node 'let) binding body))}))
(defn dropped [_] (println \"a hook that talks\") {:node (api/token-node nil)})
(defn fails [_] (throw (ex-info \"no luck\" {})))
(defn endless [x] (inc (endless x)))\n")

(defn- export
  "The files of an export with this config."
  [config]
  {(str home "config.edn") (if (string? config) config (pr-str config))
   (str home "hooks/mac.clj") hooks})

(def good
  '{:lint-as {lib.mac/defgen clojure.test/deftest}
    :hooks {:analyze-call {lib.mac/with-it hooks.mac/with-it}}})

(def everything #{"a.def-test" "a.let-test" "a.other-test"})

(deftest without-exports-an-unknown-macro-runs-on-every-change
  (is (= everything (runs project [] :elsewhere))))

(deftest exports-say-what-a-macro-of-a-dependency-defines
  (doseq [[what entry] {"a jar" (jar! (export good))
                        "a directory" (write! (temp-dir) (export good))
                        "one directory down, as malli has it"
                        (jar! (update-keys (export good) #(str "clj-kondo/" %)))}]
    (testing what
      (let [{:keys [runs err root]} (planned project [entry] :elsewhere)]
        (is (= #{"a.other-test"} runs) "both states know the macros")
        (is (= "" err))
        (is (not (.exists (io/file root ".clj-kondo"))) "nothing is written into the project"))
      (is (= #{"a.def-test"} (runs project [entry] :f)))
      (is (= #{"a.let-test"} (runs project [entry] :h))))))

(def odd-exports
  "Exports that say something wrong, too little, or try to hide a name."
  '{:good {:lint-as {lib.mac/defgen clojure.test/deftest}
           :hooks {:analyze-call {lib.mac/with-it hooks.mac/with-it}}}
    :a-hook-that-drops-the-form
    {:lint-as {lib.mac/defgen clojure.test/deftest}
     :hooks {:analyze-call {lib.mac/defgen hooks.mac/dropped lib.mac/with-it hooks.mac/dropped}}}
    :a-hook-that-throws
    {:hooks {:analyze-call {lib.mac/defgen hooks.mac/fails lib.mac/with-it hooks.mac/fails}}}
    :a-hook-without-end {:hooks {:analyze-call {lib.mac/with-it hooks.mac/endless}}}
    :a-hook-that-is-not-there {:hooks {:analyze-call {lib.mac/with-it no.such/hook}}}
    :catch-all {:lint-as {lib.mac/defgen clj-kondo.lint-as/def-catch-all
                          lib.mac/with-it clj-kondo.lint-as/def-catch-all}}
    :comment {:lint-as {lib.mac/defgen clojure.core/comment lib.mac/with-it clojure.core/comment}}
    :linters-off {:linters {:unresolved-symbol {:level :off} :unresolved-var {:level :off}
                            :unresolved-namespace {:level :off}}}
    :exclusions {:linters {:unresolved-symbol {:exclude [gen y (lib.mac/defgen) (lib.mac/with-it)]}}}
    :skipped-arguments {:skip-args [lib.mac/defgen lib.mac/with-it]}
    :config-in-call {:config-in-call {lib.mac/defgen {:ignore true} lib.mac/with-it {:ignore true}}}
    :config-in-ns {:config-in-ns {a.def-test {:ignore true} a.let-test {:ignore true}}}
    :ignored {:ignore true}
    :files-left-out {:exclude-files ".*" :output {:exclude-files [".*"] :analysis false}}})

(deftest no-export-hides-a-real-dependency
  (doseq [[what config] odd-exports
          :let [cp [(write! (temp-dir) (export config))]]]
    (testing what
      (is (contains? (runs project cp :f) "a.def-test"))
      (is (contains? (runs project cp :h) "a.let-test"))
      (is (contains? (runs project cp :elsewhere) "a.other-test")))))

(deftest who-loads-a-module-has-what-its-exported-macros-define
  (testing "a macro may register what it defines, and the test only loads the module"
    (let [files (assoc project
                       "src/a/reg.clj" "(ns a.reg (:require [lib.mac :as m] [a.core :as c]))\n(m/defgen entry (c/f 1))\n"
                       "test/a/reg_test.clj" "(ns a.reg-test (:require a.reg [clojure.test :refer [deftest is]]))\n(deftest t (is true))\n")
          cp [(jar! (export good))]]
      (is (= #{"a.def-test" "a.reg-test"} (runs files cp :f)))
      (is (= #{"a.other-test"} (runs files cp :elsewhere))))))

(deftest an-export-that-explains-nothing-leaves-the-name-uncertain
  (doseq [what [:a-hook-that-throws :a-hook-without-end :a-hook-that-is-not-there
                :linters-off :exclusions :skipped-arguments
                :config-in-call :config-in-ns :ignored :files-left-out]]
    (testing what
      (is (= everything
             (runs project [(write! (temp-dir) (export (odd-exports what)))] :elsewhere))))))

(deftest a-broken-export-is-one-line-and-the-run-goes-on
  (doseq [config ["{:lint-as {" "[1 2]" "{:lint-as 7}" "{:hooks [1]}" "#include \"gone.edn\""]]
    (testing config
      (let [{:keys [runs err out]} (planned project [(jar! (export config))] :elsewhere)]
        (is (= everything runs))
        (is (= "" out))
        (is (= 1 (count (str/split-lines err))))
        (is (str/includes? err "lib/mac")))))
  (testing "a broken export does not take a good one with it"
    (is (= #{"a.other-test"}
           (runs project [(jar! (export "{")) (jar! (export good))] :elsewhere))))
  (testing "a failing hook is one line, though two states are read"
    (let [{:keys [err]} (planned project [(jar! (export (:a-hook-that-is-not-there odd-exports)))]
                                 :elsewhere)]
      (is (= 1 (count (filter #(str/starts-with? % "murmuration:") (str/split-lines err))))))))

(deftest what-a-hook-prints-stays-out-of-the-plan
  (is (= "" (:out (planned project [(jar! (export (:a-hook-that-drops-the-form odd-exports)))]
                           :elsewhere)))))

(deftest the-first-entry-wins
  (let [drops (jar! (export (:linters-off odd-exports)))
        wrong (jar! (export '{:lint-as {lib.mac/defgen clojure.core/comment}}))]
    (is (= #{"a.other-test"} (runs project [drops (jar! (export good)) wrong] :elsewhere)))
    (is (contains? (runs project [wrong (jar! (export good))] :elsewhere) "a.def-test"))))

(deftest the-projects-own-config-wins
  (let [cp [(jar! (export good))]
        own (fn [path config] (assoc project path (pr-str config)))]
    (testing "its :lint-as over an exported :lint-as, in its config and its imports"
      (doseq [path [".clj-kondo/config.edn" ".clj-kondo/imports/lib/mac/config.edn"]]
        (is (contains? (runs (own path '{:lint-as {lib.mac/defgen clojure.core/comment}})
                             cp :elsewhere)
                       "a.def-test")
            path)))
    (testing "its :lint-as over an exported hook, which clj-kondo would ask first"
      (is (contains? (runs (own ".clj-kondo/config.edn"
                                '{:lint-as {lib.mac/with-it clojure.core/comment}})
                           cp :elsewhere)
                     "a.let-test")))
    (testing "its :lint-as for one namespace"
      (is (contains? (runs (own ".clj-kondo/config.edn"
                                '{:config-in-ns {a.def-test {:lint-as {lib.mac/defgen clojure.core/comment}}}})
                           cp :elsewhere)
                     "a.def-test")))
    (testing "imports work without a classpath, as before"
      (is (= #{"a.other-test"}
             (runs (merge project (update-keys (export good)
                                               #(str/replace % "clj-kondo.exports" ".clj-kondo/imports")))
                   [] :elsewhere))))))

(deftest a-setting-turns-exports-off
  (is (= everything
         (runs (assoc project "murmuration.edn" "{:kondo-exports false}")
               [(jar! (export good))] :elsewhere))))

(deftest a-changed-export-runs-everything
  (testing "in the project itself: a changed file nothing explains"
    (let [files (merge project
                       {"deps.edn" "{:paths [\"src\" \"resources\"] :aliases {:test {:extra-paths [\"test\"]}}}"}
                       (update-keys (export good) #(str "resources/" %)))
          {:keys [root]} (planned files [] nil)
          cp [(str (io/file root "resources"))]
          plan #(run/plan {:root root :since "HEAD" :classpath cp})]
      (is (= [] (:run (plan))))
      (write! root {(str "resources/" home "config.edn") "{}"})
      (is (= 3 (count (:run (plan)))))
      (is (some? (:all? (plan))))))
  (testing "in a directory outside: the recorded baseline no longer applies"
    (let [root (:root (planned project [] nil))
          lib (write! (temp-dir) (export good))
          state #(baseline/state root {} [(str lib)])
          before (state)]
      (is (baseline/usable? before (state)))
      (write! lib {(str home "config.edn") "{}"})
      (is (= [:classpath] (baseline/differing-keys before (state)))))))

(deftest a-changed-hook-of-the-project-itself-reads-both-states
  (let [files (merge project
                     {"deps.edn" "{:paths [\"src\" \"resources\"] :aliases {:test {:extra-paths [\"test\"]}}}"}
                     (update-keys (export good) #(str "resources/" %)))
        {:keys [root]} (planned files [] nil)
        hook (str "resources/" home "hooks/mac.clj")
        runs-with (fn [text]
                    (write! root {hook text})
                    (set (map (comp str :ns)
                              (:run (run/plan {:root root :since "HEAD"
                                               :classpath [(str (io/file root "resources"))]})))))]
    (testing "a change that explains the same names selects nothing"
      (is (= #{} (runs-with (str hooks "(defn more [] 1)\n")))))
    (testing "a change that leaves a name unknown selects the test that has it"
      (is (= #{"a.let-test"} (runs-with (str/replace hooks "'let" "'do")))))))
