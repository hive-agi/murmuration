(ns murmuration.run-test
  "The whole way on a git repository in a temp dir: edit, plan."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.run :as run])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def files
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]} :build {:v 1}}}"
   "murmuration.edn" "{:aside [\"VERSION\"]}"
   "VERSION" "1"
   "data.edn" "{}"
   "src/a/core.clj" "(ns a.core)\n(defn f [x] (inc x))\n"
   "src/a/other.clj" "(ns a.other)\n(defn g [x] x)\n"
   "test/a/core_test.clj" "(ns a.core-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (c/f 1))))\n"
   "test/a/other_test.clj" "(ns a.other-test (:require [a.other :as o] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (o/g 1))))\n"})

(defn- write! [root files]
  (doseq [[path text] files :let [f (io/file root path)]]
    (io/make-parents f)
    (spit f text)))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- plan-after
  "The plan once `edit` is written over a committed project, which is the
  directory `below` of its repository."
  [below edit]
  (let [top (.toFile (Files/createTempDirectory "murmuration-run" (make-array FileAttribute 0)))
        root (io/file top below)]
    (write! root files)
    (git! top "init" "-q")
    (git! top "add" ".")
    (git! top "commit" "-q" "-m" "first")
    (write! root edit)
    (run/plan {:root root :since "HEAD" :classpath []})))

(deftest only-what-the-change-reaches
  (doseq [below ["." "modules/one"]]
    (testing below
      (let [edit {"src/a/core.clj" "(ns a.core)\n(defn f [x] (+ 1 x))\n"}
            {:keys [run skip all?]} (plan-after below edit)]
        (is (= '[{:ns a.core-test
                  :why ["test:clojure:a.core-test" "clojure:a.core-test/t" "clojure:a.core/f"]}]
               run))
        (is (= '[a.other-test] skip))
        (is (nil? all?))))))

(deftest nothing-changed-runs-nothing
  (is (= [] (:run (plan-after "." {})))))

(deftest a-new-untracked-test-runs
  (let [text (str/replace (files "test/a/other_test.clj") "a.other-test" "a.new-test")]
    (is (= '[a.new-test] (map :ns (:run (plan-after "." {"test/a/new_test.clj" text})))))))

(deftest files-that-are-not-source
  (testing "data moves everything and is named"
    (let [{:keys [run all? because]} (plan-after "." {"data.edn" "{:a 1}"})]
      (is (= 2 (count run)))
      (is (some? all?))
      (is (= ["data.edn"] because))))
  (testing "a file put aside, or an alias no test uses, moves nothing"
    (is (= [] (:run (plan-after "." {"VERSION" "2"
                                     "deps.edn" (str/replace (files "deps.edn") ":v 1" ":v 2")})))))
  (testing "a dependency moves everything"
    (is (= 2 (count (:run (plan-after "." {"deps.edn" (str/replace (files "deps.edn") ":paths" ":deps {x/y {:mvn/version \"1\"}} :paths")})))))))
