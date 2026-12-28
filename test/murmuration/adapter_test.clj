(ns murmuration.adapter-test
  "The Clojure and git adapters on small repositories written to a temp dir."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.classpath :as classpath]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]
            [clj-kondo.core :as kondo])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "murmuration" (make-array FileAttribute 0))))

(defn- analyze [files & [outside]]
  (let [root (temp-dir)]
    (doseq [[path text] files
            :let [f (io/file root path)]]
      (io/make-parents f)
      (spit f text))
    (clj/analyze {:root root :paths ["src"] :test-paths ["test"] :outside outside})))

(def base
  {"src/a/core.clj" "(ns a.core)\n(defn f [x] (inc x))\n(defn g [x] (f x))\n(defn lonely [] 1)\n"
   "test/a/core_test.clj" "(ns a.core-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (c/g 1))))\n"
   "test/a/other_test.clj" "(ns a.other-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is true))\n"})

(defn- selected
  "Test namespaces selected when `id` moves."
  [g id]
  (set (get-in (graph/select g {:rev 1 :deltas [{:id id}]} (edges/test-ids g))
               [:value :selected])))

(defn- edit
  "Tests selected between two versions of the files."
  [old new paths]
  (let [o (analyze old)
        n (analyze new)
        {:keys [change]} (git/->change {:old o :new n :paths paths :analysed? clj/source-file?})]
    (set (get-in (graph/select [o n] change (distinct (mapcat edges/test-ids [o n])))
                 [:value :selected]))))

(def core-test "test:clojure:a.core-test")
(def other-test "test:clojure:a.other-test")

(deftest a-changed-function-selects-the-tests-that-reach-it
  (let [g (analyze base)]
    (is (edges/valid-graph? g))
    (is (not (edges/affects-all? g)))
    (is (= #{core-test} (selected g "clojure:a.core/f")))
    (is (= #{} (selected g "clojure:a.core/lonely")))))

(deftest a-usage-outside-every-definition-is-kept
  (let [g (analyze (assoc base "src/a/boot.clj"
                          "(ns a.boot (:require [a.core :as c]))\n(println (c/lonely))\n"
                          "test/a/boot_test.clj"
                          "(ns a.boot-test (:require a.boot [clojure.test :refer [deftest is]]))\n(deftest t (is true))\n"))]
    (is (= #{"test:clojure:a.boot-test"} (selected g "clojure:a.core/lonely")))))

(deftest a-protocol-call-reaches-every-implementation
  (let [g (analyze {"src/p/port.clj" "(ns p.port)\n(defprotocol P (go [this]))\n(defn run [x] (go x))\n"
                    "src/p/impl.clj" "(ns p.impl (:require [p.port :as p]))\n(defn helper [] 1)\n(defrecord R []\n  p/P\n  (go [_] (helper)))\n"
                    "test/p/port_test.clj" "(ns p.port-test (:require [p.port :as p] [clojure.test :refer [deftest is]]))\n(deftest t (is (p/run nil)))\n"})]
    (is (= #{"test:clojure:p.port-test"} (selected g "clojure:p.impl/helper")))))

(deftest a-multimethod-call-reaches-every-method
  (let [g (analyze {"src/m/multi.clj" "(ns m.multi)\n(defmulti area :kind)\n"
                    "src/m/square.clj" "(ns m.square (:require [m.multi :as m]))\n(defn sq [n] (* n n))\n(defmethod m/area :square [{:keys [n]}] (sq n))\n"
                    "test/m/multi_test.clj" "(ns m.multi-test (:require [m.multi :as m] [clojure.test :refer [deftest is]]))\n(deftest t (is (m/area {:kind :square :n 2})))\n"})]
    (is (= #{"test:clojure:m.multi-test"} (selected g "clojure:m.square/sq")))))

(deftest a-macro-user-depends-on-what-the-expansion-uses
  (let [g (analyze {"src/x/mac.clj" "(ns x.mac)\n(defn work [x] x)\n(defmacro m [x] `(work ~x))\n"
                    "test/x/mac_test.clj" "(ns x.mac-test (:require [x.mac :as x] [clojure.test :refer [deftest is]]))\n(deftest t (is (x/m 1)))\n"})]
    (is (= #{"test:clojure:x.mac-test"} (selected g "clojure:x.mac/work")))))

(deftest lookups-by-name
  (testing "a literal symbol is an edge to its target, not to everything"
    (let [g (analyze (assoc base "test/a/late_test.clj"
                            "(ns a.late-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is ((requiring-resolve 'a.core/lonely))))\n"))]
      (is (= #{"test:clojure:a.late-test"} (selected g "clojure:a.core/lonely")))
      (is (= #{core-test} (selected g "clojure:a.core/f")))))
  (testing "a computed symbol is moved by every change"
    (let [g (analyze (assoc base "test/a/late_test.clj"
                            "(ns a.late-test (:require [clojure.test :refer [deftest is]]))\n(defn look [s] (requiring-resolve s))\n(deftest t (is (look (symbol \"a.core\" \"lonely\"))))\n"))]
      (is (= #{core-test "test:clojure:a.late-test"} (selected g "clojure:a.core/f"))))))

(deftest a-namespace-named-by-a-symbol-is-used-whole
  (let [g (analyze {"src/s/suite.clj" "(ns s.suite (:require [clojure.test :refer [deftest is]]))\n(defn- fresh [] 1)\n(deftest t (is (fresh)))\n"
                    "test/s/run_test.clj" "(ns s.run-test (:require s.suite [clojure.test :as test :refer [deftest is]]))\n(deftest t (is (test/run-tests 's.suite)))\n"})]
    (is (= #{"test:clojure:s.run-test"} (selected g "clojure:s.suite/fresh")))))

(deftest an-unknown-symbol-is-an-uncertain-lookup
  (testing "a name the analysis cannot resolve moves its owner on every change, reaching the tests that reach it"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n(defn caller [] (made-by-an-unknown-macro))\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "src/a/quiet.clj" "(ns a.quiet)\n(defn quiet-fn [] 3)\n"
                      "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/caller))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                      "test/a/quiet_test.clj" "(ns a.quiet-test (:require [a.quiet :as q] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 3 (q/quiet-fn))))\n"})]
      (is (= #{"test:clojure:a.use-test" "test:clojure:a.quiet-test"}
             (selected g "clojure:a.quiet/quiet-fn"))
          "a change elsewhere moves the unresolved owner and selects its test, not an unrelated one")
      (is (not (contains? (selected g "clojure:a.quiet/quiet-fn") "test:clojure:a.other-test"))))))

(def ^:private quiet-kondo
  "A project configuration that silences every linter about an unresolved name."
  ".clj-kondo/config.edn")

(def ^:private quiet-kondo-text
  "{:linters {:unresolved-symbol {:level :off}\n            :unresolved-var {:level :off}\n            :unresolved-namespace {:level :off}}}\n")

(deftest an-unresolved-name-is-seen-when-the-project-silences-it
  (testing "project config sets the unresolved linters off; the owner is still uncertain"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n(defn caller [] (made-by-an-unknown-macro))\n(defn missing [] (a.use/no-such-var))\n(defn foreign [] (no.such.ns/thing))\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/caller))))\n"
                      quiet-kondo quiet-kondo-text})]
      (is (contains? (selected g "clojure:a.other/elsewhere") "test:clojure:a.use-test")
          "a change elsewhere still moves the unresolved owner"))))

(deftest each-use-of-an-unresolved-name-is-marked
  (testing "two functions calling the same unknown macro are both uncertain"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n(defn f1 [] (made-by-an-unknown-macro))\n(defn f2 [] (made-by-an-unknown-macro))\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/one_test.clj" "(ns a.one-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f1))))\n"
                      "test/a/two_test.clj" "(ns a.two-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (u/f2))))\n"})]
      (is (= #{"test:clojure:a.one-test" "test:clojure:a.two-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-file-with-several-namespaces-marks-them-all
  (testing "a top-level unresolved name in a second namespace still marks the first"
    (let [g (analyze {"src/a/two.clj" "(ns a.one)\n(defn one [] 1)\n\n(ns a.two)\n(defn two [] 2)\n(unknown-toplevel-call)\n"
                      "src/a/quiet.clj" "(ns a.quiet)\n(defn quiet-fn [] 3)\n"
                      "test/a/one_test.clj" "(ns a.one-test (:require [a.one :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (o/one))))\n"
                      "test/a/two_test.clj" "(ns a.two-test (:require [a.two :as t] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (t/two))))\n"
                      "test/a/quiet_test.clj" "(ns a.quiet-test (:require [a.quiet :as q] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 3 (q/quiet-fn))))\n"})]
      (is (= #{"test:clojure:a.one-test" "test:clojure:a.two-test" "test:clojure:a.quiet-test"}
             (selected g "clojure:a.quiet/quiet-fn"))))))

(deftest an-inline-ignore-is-only-an-uncertain-lookup-when-it-hides-one
  (testing "a bare ignore on the line before a definition marks that definition, not the whole module"
    (let [g (analyze {"src/a/quiet.clj" "(ns a.quiet)\n#_:clj-kondo/ignore\n(defn quiet-fn [] (made-by-unknown))\n(defn quiet-two [] 5)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/quiet_test.clj" "(ns a.quiet-test (:require [a.quiet :as q] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 4 (q/quiet-fn))))\n"
                      "test/a/quiet_two_test.clj" "(ns a.quiet-two-test (:require [a.quiet :as q] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 5 (q/quiet-two))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (= #{"test:clojure:a.other-test" "test:clojure:a.quiet-test"}
             (selected g "clojure:a.other/elsewhere"))
          "the change selects its own test and quiet-fn's test (the mark before it), not quiet-two's"))))

(deftest an-ignore-of-another-linter-is-not-an-uncertain-lookup
  (testing "#_{:clj-kondo/ignore [:deprecated-var]} hides nothing this adapter reads"
    (let [g (analyze {"src/a/quiet.clj" "(ns a.quiet)\n#_{:clj-kondo/ignore [:deprecated-var]}\n(defn quiet-fn [] 1)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/quiet_test.clj" "(ns a.quiet-test (:require [a.quiet :as q] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (q/quiet-fn))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (= #{"test:clojure:a.other-test"} (selected g "clojure:a.other/elsewhere"))))))

(deftest a-list-ignore-of-an-unresolved-linter-marks-the-next-definition
  (testing "#_{:clj-kondo/ignore [:unresolved-symbol]} on the line before a definition marks it"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n#_{:clj-kondo/ignore [:unresolved-symbol]}\n(defn f2 [] (made-by-an-unknown-macro))\n(defn f3 [] 3)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/two_test.clj" "(ns a.two-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (u/f2))))\n"
                      "test/a/three_test.clj" "(ns a.three-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 3 (u/f3))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (= #{"test:clojure:a.two-test" "test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(defn- uncertain?
  "Is the owner of `src/a/use.clj` marked uncertain: does a change to `other`
  select the test that reaches `a.use`?"
  [files]
  (let [g (analyze (merge {"src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                           "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                           "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"}
                          files))]
    (contains? (selected g "clojure:a.other/elsewhere") "test:clojure:a.use-test")))

(deftest every-way-a-hiding-keyword-is-written-still-reports-the-name
  (testing "an ignore over several lines"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n#_{:clj-kondo/ignore\n   [:unused-binding\n    :unresolved-symbol]}\n(defn f [] (made-by-unknown))\n"})))
  (testing "an ignore map with other keys"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n#_{:why \"generated\" :clj-kondo/ignore [:unresolved-symbol]}\n(defn f [] (made-by-unknown))\n"})))
  (testing "a namespaced map in an inline ignore"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n#_#:clj-kondo{:ignore [:unresolved-symbol]}\n(defn f [] (made-by-unknown))\n"})))
  (testing "a namespaced map in ns metadata"
    (is (uncertain? {"src/a/use.clj" "(ns a.use #:clj-kondo{:config '{:linters {:unresolved-symbol {:level :off}}}})\n(defn f [] (made-by-unknown))\n"})))
  (testing "a reader conditional in the map, in a .cljc file"
    (is (uncertain? {"src/a/use.cljc" "(ns a.use)\n#?(:clj {:clj-kondo/ignore [:unresolved-symbol]} :cljs {})\n(defn f [] (made-by-unknown))\n"})))
  (testing "a second ignore on the line, the first another linter"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n#_{:clj-kondo/ignore [:unused-binding]} #_{:clj-kondo/ignore [:unresolved-symbol]}\n(defn f [] (made-by-unknown))\n"})))
  (testing "a set in an inline ignore"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n#_{:clj-kondo/ignore #{:unresolved-symbol}}\n(defn f [] (made-by-unknown))\n"}))))

(deftest an-ignore-before-a-call-marks-the-module-not-the-next-definition
  (let [g (analyze {"src/a/use.clj" "(ns a.use)\n#_:clj-kondo/ignore\n(println (made-by-unknown))\n(defn f [] 2)\n"
                    "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                    "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (u/f))))\n"
                    "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})
        star (set (for [e (:edges g) :when (= "*" (:to e))] (:from e)))]
    (is (= #{"clojure:a.use"} star)
        "the unresolved name is top-level, so the module is uncertain and the definition after the ignore is not")))

(deftest ns-metadata-config-and-call-config-cannot-hide-a-name
  (testing ":clj-kondo/config in ns metadata"
    (is (uncertain? {"src/a/use.clj" "(ns a.use {:clj-kondo/config {:linters {:unresolved-symbol {:level :off}}}})\n(defn f [] (made-by-unknown))\n"})))
  (testing ":clj-kondo/ignore in ns metadata"
    (is (uncertain? {"src/a/use.clj" "(ns a.use {:clj-kondo/ignore [:unresolved-symbol]})\n(defn f [] (made-by-unknown))\n"})))
  (testing ":config-in-ns in the project config"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n(defn f [] (made-by-unknown))\n"
                     ".clj-kondo/config.edn" "{:config-in-ns {a.use {:linters {:unresolved-symbol {:level :off}}}}}"})))
  (testing ":config-in-ns with a bare ignore"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n(defn f [] (made-by-unknown))\n"
                     ".clj-kondo/config.edn" "{:config-in-ns {a.use {:ignore [:unresolved-symbol]}}}"})))
  (testing ":config-in-call in the project config"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n(defn f [] (made-by-unknown))\n"
                     ".clj-kondo/config.edn" "{:config-in-call {a.use/f {:linters {:unresolved-symbol {:level :off}}}}}"})))
  (testing ":config-in-call with a bare ignore"
    (is (uncertain? {"src/a/use.clj" "(ns a.use)\n(defn f [] (made-by-unknown))\n"
                     ".clj-kondo/config.edn" "{:config-in-call {a.use/f {:ignore [:unresolved-symbol]}}}"}))))

(deftest a-projects-own-exclude-still-does-not-hide-a-name
  (is (uncertain? {"src/a/use.clj" "(ns a.use)\n(defn f [] (made-by-unknown))\n"
                   ".clj-kondo/config.edn" "{:linters {:unresolved-symbol {:exclude [made-by-unknown]}}}"})))

(deftest an-exclusion-clj-kondo-ships-costs-nothing
  (testing "clojure.test/is [thrown? thrown-with-msg?] is kept"
    (let [g (analyze {"src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/throw_test.clj" "(ns a.throw-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is (thrown? Exception (throw (Exception. \"x\")))))\n(deftest u (is (thrown-with-msg? Exception #\"x\" (throw (Exception. \"x\")))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (= #{"test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))
          "the test with thrown? is not uncertain and is skipped on an unrelated change")))
  (testing "a project setting :exclude to clj-kondo's own still costs nothing"
    (is (= #{"test:clojure:a.other-test"}
           (let [g (analyze {"src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                             "test/a/throw_test.clj" "(ns a.throw-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is (thrown? Exception (throw (Exception. \"x\")))))\n"
                             "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
             (selected g "clojure:a.other/elsewhere"))))))

(deftest hooks-lint-as-and-imported-configs-keep-working
  (testing "a :lint-as from the project config makes a macro a definition"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n#_:clj-kondo/ignore\n(made-up/defthing f [] 1)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                      ".clj-kondo/config.edn" "{:lint-as {made-up/defthing clojure.core/defn}}"})]
      (is (= #{"test:clojure:a.use-test"} (selected g "clojure:a.use/f"))
          "the defined var f is selected, and no ignore makes it uncertain")))
  (testing "an imported config's :lint-as applies"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n(made-up/defthing f [] 1)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                      ".clj-kondo/imports/made-up/config.edn" "{:lint-as {made-up/defthing clojure.core/defn}}"})]
      (is (= #{"test:clojure:a.use-test"} (selected g "clojure:a.use/f"))
          "the imported config is still resolved and linted-in")))
  (testing "a hook from the project config is loaded and expands"
    (let [g (analyze {"src/a/use.clj" "(ns a.use)\n(made-up/defthing f [] 1)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                      ".clj-kondo/config.edn" "{:hooks {:analyze-call {made-up/defthing my-hooks/defthing}}}"
                      ".clj-kondo/my_hooks.clj" "(ns my-hooks (:require [clj-kondo.hooks-api :as api]))\n(defn defthing [{:keys [node]}]\n  (let [children (rest (:children node))]\n    {:node (api/list-node (list* (api/token-node 'defn) children))}))\n"})]
      (is (= #{"test:clojure:a.use-test"} (selected g "clojure:a.use/f"))
          "the hook's expansion defines f, which its test reaches"))))

(deftest a-definition-that-does-not-say-what-defined-it
  (testing "clj-kondo gives no :defined-by for a macro linted as def-catch-all"
    (let [files {"src/a/mac.clj" "(ns a.mac)\n(defmacro defthing [n v] `(def ~n ~v))\n"
                 "src/a/use.clj" "(ns a.use (:require [a.mac :as m]))\n(m/defthing thing 1)\n(defn f [] thing)\n"
                 "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                 "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"
                 "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"
                 ".clj-kondo/config.edn" "{:lint-as {a.mac/defthing clj-kondo.lint-as/def-catch-all}}"}
          g (analyze files)]
      (is (= :definition (:kind (some #(when (= "clojure:a.use/thing" (:id %)) %) (:subjects g)))))
      (is (= #{"test:clojure:a.use-test"} (selected g "clojure:a.use/thing")))
      (is (= #{"test:clojure:a.other-test"} (selected g "clojure:a.other/elsewhere")))
      (is (= #{"test:clojure:a.use-test"}
             (edit files (update files "src/a/use.clj" #(.replace ^String % "thing 1" "thing 2"))
                   ["src/a/use.clj"]))))))

(deftest the-temporary-copy-is-deleted-also-on-an-exception
  (let [kondo-tmp #(set (for [^java.io.File f (or (.listFiles (io/file "/tmp")) [])
                              :when (.startsWith (.getName f) "murmuration-kondo")]
                          (.getName f)))
        before (kondo-tmp)
        root (temp-dir)]
    (doseq [[p t] {"src/a/use.clj" "(ns a.use)\n#_:clj-kondo/ignore\n(defn f [] (made-by-unknown))\n"}]
      (let [f (io/file root p)]
        (io/make-parents f)
        (spit f t)))
    (with-redefs [kondo/run! (fn [& _] (throw (ex-info "boom" {})))]
      (is (thrown? Exception (clj/analyze {:root root :paths ["src"] :test-paths ["test"]}))))
    (is (= before (kondo-tmp)) "no temp copy is left behind after a failed analysis")))

(deftest texts-and-positions-come-from-the-original-file
  (let [files {"src/a/use.clj" "(ns a.use)\n(defn f [] #_:clj-kondo/ignore (made-by-unknown))\n"
               "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
               "test/a/use_test.clj" "(ns a.use-test (:require [a.use :as u] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (u/f))))\n"
               "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"}
        g (analyze files)
        subj (some #(when (= "clojure:a.use/f" (:id %)) %) (:subjects g))]
    (is (= #{"test:clojure:a.use-test" "test:clojure:a.other-test"}
           (selected g "clojure:a.other/elsewhere")))
    (is (= (subject/body-hash
            (pr-str ["(defn f [] #_:clj-kondo/ignore (made-by-unknown))"]))
           (:body-hash subj))
        "the definition's hash is of the original text, not the unhidden copy")
    (is (every? #(not (.startsWith ^String % "/")) (remove nil? (map :file (:subjects g))))
        "file names in the graph are the original relative paths, not the temp copy")
    (is (= #{"src/a/use.clj" "src/a/other.clj" "test/a/use_test.clj" "test/a/other_test.clj"}
           (set (keep :file (:subjects g)))))))

(def outside-lib
  {"lib/api.clj" "(ns lib.api (:require [lib.inner :as i]))\n(defmacro check [x] `(i/work ~x))\n"
   "lib/inner.clj" "(ns lib.inner (:require [a.core :as c]))\n(defn work [x] (c/lonely))\n"
   "lib/apart.clj" "(ns lib.apart)\n(defn work [x] x)\n"
   "a/core.clj" "(ns a.core)\n(defn older-release-of-the-project [])\n"})

(deftest a-dependency-that-calls-back
  (let [files (assoc base "test/a/lib_test.clj"
                     "(ns a.lib-test (:require [lib.api :as l] [clojure.test :refer [deftest is]]))\n(deftest t (is (l/check 1)))\n")
        found (classpath/callbacks outside-lib #{"a.core" "a.core-test"})]
    (is (= #{"lib/api.clj" "lib/inner.clj"} (set (keys found))))
    (is (= #{} (selected (analyze files) "clojure:a.core/lonely")) "without its source it is not seen")
    (let [g (analyze files (classpath/export! found (temp-dir)))]
      (is (= #{"test:clojure:a.lib-test"} (selected g "clojure:a.core/lonely")))
      (is (= #{core-test} (selected g "clojure:a.core/f")))
      (is (= 3 (count (edges/test-ids g)))))))

(deftest a-file-that-cannot-be-read-selects-everything
  (let [g (analyze (assoc base "src/a/broken.clj" "(ns a.broken)\n(defn f [\n"))]
    (is (edges/affects-all? g))
    (is (= #{core-test other-test} (selected g "clojure:a.core/lonely")))))

(deftest between-two-revisions
  (testing "one body changed"
    (is (= #{core-test}
           (edit base (update base "src/a/core.clj" #(.replace ^String % "(inc x)" "(+ 1 x)"))
                 ["src/a/core.clj"]))))
  (testing "a new definition above the others moves only itself"
    (is (= ["clojure:a.core/fresh"]
           (map :id (git/subject-deltas
                     (analyze base)
                     (analyze (update base "src/a/core.clj"
                                      #(.replace ^String % "(defn f " "(defn fresh [] 2)\n\n(defn f "))))))))
  (testing "a changed top-level call moves the module and the tests that load it"
    (let [with (fn [n] (assoc base "src/a/core.clj"
                              (str "(ns a.core)\n(defn f [x] x)\n(println " n ")\n(defn g [x] (f x))\n")))]
      (is (= #{core-test} (edit (with 1) (with 2) ["src/a/core.clj"])))))
  (testing "a blank line inside a string is a change"
    (let [with (fn [s] (assoc base "src/a/core.clj" (str "(ns a.core)\n(defn f [x] " (pr-str s) ")\n(defn g [x] (f x))\n")))
          raw (fn [s] (update (with "@") "src/a/core.clj" #(.replace ^String % "@" ^String s)))]
      (is (= #{core-test} (edit (raw "a\n\nb") (raw "a\nb") ["src/a/core.clj"])))))
  (testing "a deleted function still selects its old test"
    (is (contains? (edit base (update base "src/a/core.clj" #(.replace ^String % "(defn f [x] (inc x))\n" ""))
                         ["src/a/core.clj"])
                   core-test)))
  (testing "deps.edn selects everything, a readme nothing"
    (is (= #{core-test other-test} (edit base base ["deps.edn"])))
    (is (= #{} (edit base base ["README.md"]))))
  (testing "a file the project puts aside moves only what reads files"
    (let [reads (assoc base "test/a/file_test.clj"
                       "(ns a.file-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is (slurp \"VERSION\")))\n")
          g (analyze reads)
          {:keys [change unknown]} (git/->change {:old g :new g :paths ["VERSION" "build.clj"]
                                                  :analysed? #{} :aside? #{"VERSION"}})]
      (is (= ["build.clj"] unknown))
      (is (= #{"test:clojure:a.file-test"}
             (set (get-in (graph/select g (dissoc change :affects-all?) (edges/test-ids g))
                          [:value :selected])))))))

(deftest only-what-a-test-run-uses-of-deps-edn
  (let [with (fn [version build] (pr-str {:deps {'x/y {:mvn/version version}}
                                          :aliases {:test {:extra-paths ["test"]} :build {:v build}}}))]
    (is (clj/same-basis? (with "1" 1) (with "1" 2) [:test]))
    (is (not (clj/same-basis? (with "1" 1) (with "2" 1) [:test])))
    (is (not (clj/same-basis? (with "1" 1) (with "1" 2) [:test :build])))
    (is (not (clj/same-basis? "" "{" [:test])))))

(defn- path-files
  "A project with a library function that takes an options map, the text of a
  test that passes a path to it, and an unrelated test."
  [test-text]
  {"src/a/walk.clj" "(ns a.walk)\n(defn walk [opts] opts)\n"
   "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
   "test/a/walk_test.clj" test-text
   "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})

(defn- uncertain-owners
  "The owners marked uncertain: every subject with an edge to \"*\"."
  [g]
  (set (for [e (:edges g) :when (= "*" (:to e))] (:from e))))

(deftest a-string-that-names-a-path-of-the-project-is-an-uncertain-lookup
  (testing "a path passed to a function marks the test that passes it uncertain"
    (let [g (analyze (path-files "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk {:roots [\"src\"]}))))\n"))]
      (is (contains? (uncertain-owners g) "clojure:a.walk-test/t"))
      (is (= #{"test:clojure:a.walk-test"}
             (selected g "clojure:a.walk/walk")))
      (is (= #{"test:clojure:a.walk-test" "test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-string-that-names-no-path-is-no-uncertain-lookup
  (testing "a library call with words that name nothing is not marked"
    (let [g (analyze (path-files "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk {:roots [\"not-here\"] :label \"a phrase\"}))))\n"))]
      (is (not (contains? (uncertain-owners g) "clojure:a.walk-test/t")))
      (is (= #{"test:clojure:a.walk-test"} (selected g "clojure:a.walk/walk")))
      (is (= #{"test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-path-word-in-a-comment-docstring-or-ns-form-is-no-uncertain-lookup
  (testing "a comment, a docstring sentence and an ns form give no mark"
    (let [g (analyze (path-files "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is testing]]))\n;; \"src\" is where the code lives\n(deftest t (testing \"walks src files\" (is (= 1 (w/walk 1)))))\n"))]
      (is (not (contains? (uncertain-owners g) "clojure:a.walk-test/t")))
      (is (= #{"test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere")))))
  (testing "a path named in an ns form gives no mark"
    (let [g (analyze {"src/a/use.clj" "(ns a.use {:roots [\"src\"]})\n(defn f [] 1)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (not (contains? (uncertain-owners g) "clojure:a.use"))
          "the place inside the ns form marks neither the definition nor its module")
      (is (= #{"test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-change-in-a-directory-named-by-a-string-selects-the-test-that-names-it
  (testing "end to end through analyze and the selection"
    (let [files (path-files "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk {:roots [\"src\"]}))))\n")
          changed (update files "src/a/walk.clj" #(.replace ^String % "opts" "opts2"))]
      (is (= #{"test:clojure:a.walk-test"}
             (edit files changed ["src/a/walk.clj"]))
          "a change under src/ selects the test that names src, not the unrelated one")
      (is (= #{"test:clojure:a.walk-test" "test:clojure:a.other-test"}
             (edit files (update files "src/a/other.clj" #(.replace ^String % "2" "3"))
                   ["src/a/other.clj"]))))))

(deftest a-relative-root-finds-its-own-directories
  (testing "the predicate built from a relative root: the command line passes root \".\""
    (let [p (clj/path-predicate ".")]
      (is (true? (p "src")) "an existing directory under the relative root")
      (is (true? (p ".")) "the root itself")
      (is (false? (p "..")) "a path that leaves the root")
      (is (false? (p "")) "an empty string"))))

(deftest a-semicolon-inside-a-string-does-not-hide-a-path-on-the-same-line
  (testing "(f \"a;b\" \"src\"): the string after a semicolon in a string is still a place"
    (let [places (clj/named-paths #(= % "src") "src/a/use.clj"
                                  "(ns a.use)\n(defn f [] (g \"a;b\" \"src\"))\n" [])]
      (is (= 1 (count places)))
      (is (= 2 (:row (first places))))))
  (testing "a whole-line comment gives none"
    (is (empty? (clj/named-paths #(= % "src") "src/a/use.clj"
                                 "(ns a.use)\n   ;; \"src\" is the code\n(defn f [] 1)\n" []))))
  (testing "a place in a file marks its owner uncertain"
    (let [g (analyze {"src/a/walk.clj" "(ns a.walk)\n(defn walk [opts] opts)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/walk_test.clj" "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk [\"a;b\" \"src\"]))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (contains? (uncertain-owners g) "clojure:a.walk-test/t"))
      (is (= #{"test:clojure:a.walk-test" "test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-path-with-a-space-or-punctuation-inside-is-one-candidate
  (testing "the text between two consecutive quotes is one candidate, not one word"
    (let [places (clj/named-paths #(= % "test/fixtures/sample data.edn") "src/a/use.clj"
                                  "(ns a.use)\n(defn f [] (load-it \"test/fixtures/sample data.edn\"))\n" [])]
      (is (= [{:filename "src/a/use.clj" :row 2 :col 22}] places))))
  (testing "a file with a space in its name marks its owner uncertain"
    (let [g (analyze {"src/a/walk.clj" "(ns a.walk)\n(defn walk [opts] opts)\n"
                      "src/a/sample data.edn" "{}\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/walk_test.clj" "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk \"src/a/sample data.edn\"))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (contains? (uncertain-owners g) "clojure:a.walk-test/t"))
      (is (= #{"test:clojure:a.walk-test" "test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-file-named-relative-to-a-source-directory-counts
  (testing "the predicate also takes the source dirs: a file below one counts, a directory does not"
    (let [p (clj/path-predicate "." ["src"] ["test"])]
      (is (true? (p "murmuration/adapter/clojure.clj")) "a file below src/")
      (is (true? (p "murmuration/adapter_test.clj")) "a file below test/")
      (is (false? (p "murmuration/adapter/not_a_file.clj")) "a name that exists nowhere")
      (is (false? (p "murmuration")) "a directory counts only relative to the root")
      (is (true? (p "src/murmuration")) "a directory relative to the root")
      (is (true? (p ".")) "the root itself")))
  (testing "end to end: a test naming a file below a source dir is uncertain"
    (let [g (analyze {"src/a/walk.clj" "(ns a.walk)\n(defn walk [opts] opts)\n"
                      "src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/walk_test.clj" "(ns a.walk-test (:require [a.walk :as w] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (w/walk \"a/walk.clj\"))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (contains? (uncertain-owners g) "clojure:a.walk-test/t"))
      (is (= #{"test:clojure:a.walk-test" "test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest ordinary-words-that-happen-to-be-paths-are-not-candidates
  (testing "a string handed to =, not= or a clojure.string function is no place"
    (let [p #(= % "test")
          no-place (fn [line] (clj/named-paths p "src/a/use.clj" (str "(ns a.use)\n" line) []))]
      (is (empty? (no-place "(defn f [x] (= \"test\" x))\n")))
      (is (empty? (no-place "(defn f [x] (not= \"test\" x))\n")))
      (is (empty? (no-place "(defn f [xs] (str/join \"test\" xs))\n")))
      (is (empty? (no-place "(defn f [xs] (string/join \"test\" xs))\n")))
      (is (seq (no-place "(defn f [xs] (clojure.string/upper-case \"test\"))\n"))
          "a clojure.string function that returns its text does not exempt")))
  (testing "a dot handed to str or format is no place"
    (let [p #(= % ".")
          no-place (fn [line] (clj/named-paths p "src/a/use.clj" (str "(ns a.use)\n" line) []))]
      (is (empty? (no-place "(defn f [a b] (str a \".\" b))\n")))
      (is (empty? (no-place "(defn f [a] (format \"%s.\" a))\n")))))
  (testing "a path in a call that is none of those still counts"
    (is (seq (clj/named-paths #(= % "src") "src/a/use.clj"
                              "(ns a.use)\n(defn f [] (g \"src\"))\n" []))))
  (testing "a head is read from tokens outside string literals"
    (is (seq (clj/named-paths #(= % "src") "src/a/use.clj"
                              "(ns a.use)\n(defn f [] (f \"(=\" \"src\"))\n" []))))
  (testing "with no open parenthesis on the line a candidate still counts"
    (is (seq (clj/named-paths #(= % "src") "src/a/use.clj"
                              "(ns a.use)\n(def opts \"src\")\n" []))))
  (testing "an equality check on a real path is no place, so it does not mark its owner"
    (let [g (analyze {"src/a/other.clj" "(ns a.other)\n(defn elsewhere [] 2)\n"
                      "test/a/eq_test.clj" "(ns a.eq-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is (= \"test\" (System/getProperty \"user.dir\"))))\n"
                      "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})]
      (is (not (contains? (uncertain-owners g) "clojure:a.eq-test/t")))
      (is (= #{"test:clojure:a.other-test"}
             (selected g "clojure:a.other/elsewhere"))))))

(deftest a-path-is-seen-when-it-is-not-surely-an-ordinary-word
  (let [places (fn [line] (clj/named-paths #(= % "src") "src/a/use.clj"
                                           (str "(ns a.use)\n" line) []))]
    (testing "a line on which a multi-line string ends"
      (is (seq (places "   end of the text\" (scan \"src\"))\n"))))
    (testing "a nested form before the candidate"
      (is (seq (places "(scan (= a b) \"src\")\n")))
      (is (seq (places "(scan (str/trim x) \"src\")\n"))))
    (testing "a clojure.string function that returns its text"
      (is (seq (places "(scan (str/replace \"src\" x y))\n"))))
    (testing "a candidate inside another form, not a direct argument"
      (is (seq (places "(scan (str/join \"/\" [\"src\" \"a\"]))\n"))))
    (testing "an escaped quote earlier on the line"
      (is (seq (places "(scan \"a\\\"b\" \"src\")\n"))))
    (testing "a quote character literal earlier on the line"
      (is (seq (places "(scan \\\" \"src\")\n"))))))
