(ns shop.shipping)

(defmulti cost
  "What sending a parcel costs, in cents."
  :method)

(defmethod cost :standard [_] 500)
