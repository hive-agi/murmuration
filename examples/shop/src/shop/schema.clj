(ns shop.schema)

(def Item
  [:map
   [:name :string]
   [:cents [:int {:min 0}]]
   [:quantity [:int {:min 1}]]])
