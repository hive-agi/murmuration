(ns shop.shipping-test
  (:require [clojure.test :refer [deftest is]]
            [shop.express]
            [shop.shipping :as shipping]))

(deftest every-way-to-send
  (is (= 500 (shipping/cost {:method :standard :kilos 3})))
  (is (= 1600 (shipping/cost {:method :express :kilos 3}))))
