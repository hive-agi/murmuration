(ns shop.greeting-test
  (:require [clojure.test :refer [deftest is]]
            [shop.greeting :as greeting]))

(deftest a-customer-is-welcome
  (is (= "Welcome, Ana" (greeting/hello "Ana"))))
