(ns shop.cart-test
  (:require [clojure.test :refer [deftest is]]
            [shop.cart :as cart]))

(deftest a-cart-adds-its-lines
  (is (= 0 (cart/total [])))
  (is (= 330 (cart/total [{:name "tea" :cents 100 :quantity 2}
                          {:name "cup" :cents 100 :quantity 1}]))))
