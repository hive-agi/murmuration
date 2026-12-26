(ns murmuration.subject-test
  (:require [clojure.test :refer [deftest is testing]]
            [murmuration.subject :as subject]))

(deftest make-hashes-exactly
  (testing "same text, same hash"
    (is (= (subject/body-hash "(+ a b)") (subject/body-hash "(+ a b)"))))
  (testing "a change inside a string literal is not hidden"
    (is (not= (subject/body-hash "\"a\n\nb\"")
              (subject/body-hash "\"a\nb\""))))
  (testing "trailing space is a change too at the core level"
    (is (not= (subject/body-hash "(+ a b) ")
              (subject/body-hash "(+ a b)"))))
  (testing "hash forms"
    (is (re-matches #"i:[0-9a-f]{64}" (subject/interface-hash "x")))
    (is (re-matches #"b:[0-9a-f]{64}" (subject/body-hash "x")))))

(deftest ids
  (is (= "clojure:my.ns/fn" (subject/id "clojure" "my.ns" "fn")))
  (is (= "clojure:my.ns" (subject/id "clojure" "my.ns")))
  (is (= "file:src/a/b.clj" (subject/file-id "src/a/b.clj")))
  (is (= "resource:data/x.edn" (subject/resource-id "data/x.edn"))))

(deftest subject-shape
  (let [s (subject/make {:id "clojure:m/add" :kind :definition :lang "clojure"
                         :module "m" :name "add" :interface "[a b]"
                         :body "(+ a b)"})]
    (is (subject/valid? s))
    (is (= :definition (:kind s)))
    (is (= "clojure" (:lang s)))
    (is (not (contains? s :interface)))
    (is (not (contains? s :body))))
  (is (thrown? #?(:clj Exception :cljs :default)
               (subject/make {:id "clojure:m/x" :kind :bogus :lang "clojure"})))
  (testing "neutral kinds"
    (is (= #{:module :definition :dispatch :test :file :resource}
           (set subject/kinds)))))
