(ns shop.express
  (:require [shop.shipping :as shipping]))

(defmethod shipping/cost :express [{:keys [kilos]}]
  (+ 1000 (* 200 kilos)))
