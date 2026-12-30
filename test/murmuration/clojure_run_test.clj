(ns murmuration.clojure-run-test
  "A Clojure project the whole way, from an edit to the exit code: what the
  exported clj-kondo configs select, and how a test that cannot load ends."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test :refer [deftest is testing]]
            [kaocha.classpath :as kcp]
            [murmuration.kondo-exports-test :as base]
            [murmuration.run :as run])
  (:import (java.io StringWriter)))

(def project
  "lib.mac is a library that is not there: only its clj-kondo config is."
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]}}}"
   "src/crun/core.clj" "(ns crun.core)\n(defn f [x] (inc x))\n"
   "src/crun/other.clj" "(ns crun.other)\n(defn elsewhere [] 2)\n"
   "test/crun/def_test.clj" "(ns crun.def-test (:require [lib.mac :as m] [crun.core :as c]))\n(m/defgen gen (c/f 1))\n"
   "test/crun/other_test.clj" "(ns crun.other-test (:require [crun.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (o/elsewhere))))\n"})

(defn- run-after
  "The exit code of murmuration.run and what it printed, after `edit` is made to
  the committed project."
  [[path from to]]
  (let [root (:root (base/planned project [] nil))
        property "java.class.path"
        before (System/getProperty property)
        said (StringWriter.)]
    (base/write! root {path (str/replace (project path) from to)})
    (run! #(kcp/add-classpath (io/file root %)) ["src" "test"])
    (try
      (System/setProperty property (str (base/jar! (base/export base/good))))
      [(binding [*out* said *err* said test/*test-out* said] (run/exit-code [] root))
       (str said)]
      (finally (System/setProperty property before)))))

(deftest exports-select-and-a-missing-library-is-not-run
  (testing "the export explains the macro, so the test that lacks its library is not selected"
    (let [[code said] (run-after ["src/crun/other.clj" "2" "(+ 1 1)"])]
      (is (= 0 code) said)
      (is (str/includes? said "Testing crun.other-test"))
      (is (not (str/includes? said "lib.mac")) said)))
  (testing "selected, that test is not run, and the library is named"
    (let [[code said] (run-after ["src/crun/core.clj" "(inc x)" "(+ 1 x)"])]
      (is (= 2 code) said)
      (is (str/includes? said "murmuration: not run, a dependency of the project is missing: the namespace lib.mac is not on the classpath")
          said)
      (is (not (str/includes? said "Testing crun.other-test"))))))
