(ns shop.price
  (:require [malli.core :as m]
            [shop.schema :as schema]))

(defn with-tax
  "Cents with ten per cent of tax, rounded down."
  [cents]
  (quot (* cents 110) 100))

(defn line-total
  "What one line of a cart costs, in cents."
  [item]
  (when-not (m/validate schema/Item item)
    (throw (ex-info "not an item" {:item item})))
  (with-tax (* (:cents item) (:quantity item))))

(m/=> line-total [:=> [:cat schema/Item] :int])
