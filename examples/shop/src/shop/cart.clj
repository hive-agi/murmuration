(ns shop.cart
  (:require [shop.price :as price]))

(defn total
  "What a cart costs, in cents."
  [items]
  (reduce + 0 (map price/line-total items)))
