(ns shop.price-test
  (:require [clojure.test :refer [deftest is]]
            [shop.price :as price]))

(deftest a-line-with-tax
  (is (= 220 (price/line-total {:name "tea" :cents 100 :quantity 2}))))

(deftest an-item-is-checked
  (is (thrown? clojure.lang.ExceptionInfo
               (price/line-total {:name "tea" :cents -1 :quantity 2}))))
