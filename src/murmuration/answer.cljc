(ns murmuration.answer
  "How an answer reads to an operator. Never says safe.")

(defn explain
  "One line: strength, counts, whether everything was selected, and that the
  answer is assumed."
  [ans]
  (let [v (:value ans)
        w (:witness ans)
        n #(count %)]
    (str (name (:strength ans))
         ": " (n (:selected v)) " selected, "
         (n (:skipped v)) " skipped, "
         (n (:unresolved v)) " unresolved"
         (when (:affects-all? w) " (selected all)")
         "; " (if (= :assumed (:strength ans))
                 "assumed from static analysis, not proven safe"
                 "not proven safe"))))
