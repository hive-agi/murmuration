(ns murmuration.branches-test
  "What a reader with other features sees of a text."
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [murmuration.adapter.branches :as branches])
  (:import (java.util StringTokenizer)))

(defn- seen
  "The words that a reader with `features` sees of `text`."
  [text features]
  (let [found (:text (branches/select text features))]
    (is (= (map count (str/split-lines text)) (map count (str/split-lines found)))
        "no place moves")
    (str/join " " (enumeration-seq (StringTokenizer. found)))))

(deftest the-branch-of-the-reader
  (are [text features words] (= words (seen text features))
    "(f #?(:bb 1 :clj 2))"                #{:bb :clj}  "(f 1 )"
    "(f #?(:clj 2 :bb 1))"                #{:bb :clj}  "(f 2 )"
    "(f #?(:cljs 1 :default 2))"          #{:rust}     "(f 2 )"
    "(f #?(:cljs 1))"                     #{:rust}     "(f )"
    "[#?@(:lpy [1 2] :clj [3])]"          #{:lpy}      "[ 1 2 ]"
    "#?(:lpy #?(:clj 1 :lpy 2) :clj 3)"   #{:lpy}      "2"
    "#?(:lpy ^:x (a) :clj 3)"             #{:lpy}      "^:x (a)"
    "(f \"#?(:lpy 1)\" #?(:lpy \")\"))"   #{:lpy}      "(f \"#?(:lpy 1)\" \")\" )"
    "(f #?(:clj 1\n:lpy 2\n))"            #{:lpy}      "(f 2 )"
    "(f #?(:default 1))"                  #{}          "(f 1 )"))

(deftest a-feature-that-nobody-knows
  (are [text features places] (= places (:undecided (branches/select text features)))
    "#?(:lpy311+ 1 :lpy 2)"                  #{:lpy}  [[1 1]]
    "#?(:lpy 2 :lpy311+ 1)"                  #{:lpy}  []
    "#?(:cljs 1 :lpy 2)"                     #{:lpy}  []
    "(f\n #?(:lpy #?(:mine 1 :default 2)))"  #{:lpy}  [[2 10]]
    "#?(:mine 1)"                            #{:lpy}  [[1 1]]))

(deftest what-is-left-as-it-is
  (testing "a text without conditionals"
    (is (= {:text "(f 1)" :undecided []} (branches/select "(f 1)" #{:bb}))))
  (testing "a text that cannot be parsed: whoever analyses it says so"
    (is (= {:text "(f #?(:bb 1)" :undecided []} (branches/select "(f #?(:bb 1)" #{:bb})))))
