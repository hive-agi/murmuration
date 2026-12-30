(ns murmuration.causes
  "Why a plan runs what it runs, for the person who reads it: the reasons that a
  graph gives for its uncertain lookups (:uncertain), and the subjects that made
  everything run. The reasons are texts of the analyzer; nothing here reads them."
  (:require [clojure.string :as str]
            [murmuration.edges :as edges]))

(defn- reasons
  "The reasons for the uncertain lookup of `id`: those of the graph of now, else
  those of an older graph, which say so."
  [graphs id]
  (or (seq (get-in (last graphs) [:uncertain id]))
      (distinct (for [graph (butlast graphs)
                      reason (get-in graph [:uncertain id])]
                  (str reason " (before the change)")))))

(defn always
  "The causes of the tests in `run` that every change selects, those whose :why
  ends with \"*\": [{:cause text :tests [name]}], the cause with the most tests
  first. `graphs` are the old and the new one. A lookup without a reason is not
  here; its :why still names it."
  [graphs run]
  (->> (for [{:keys [ns why]} run
             :when (= "*" (peek (vec why)))
             reason (reasons graphs (peek (pop (vec why))))]
         [reason (str ns)])
       (reduce (fn [m [reason test]] (update m reason (fnil conj (sorted-set)) test)) {})
       (map (fn [[reason tests]] {:cause reason :tests (vec tests)}))
       (sort-by (juxt (comp - count :tests) :cause))
       vec))

(defn moved-triggers
  "The subjects of `change` that move everything by an edge from \"*\", a file by
  its path."
  [graphs change]
  (let [moved (set (map :id (:deltas change)))]
    (vec (sort (distinct (for [{:keys [from to]} (apply edges/union-edges graphs)
                               :when (and (= "*" from) (contains? moved to))]
                           (if (str/starts-with? to "file:") (subs to 5) to)))))))

(def ^:private named 5)

(defn lines
  "The lines for the value of `always`. `one` and `many` are the nouns for what
  runs."
  [causes one many]
  (when (seq causes)
    (into ["runs on every change:"]
          (mapcat (fn [{:keys [cause tests]}]
                    (let [n (count tests)]
                      [(str "  " cause)
                       (str "    " n " " (if (= 1 n) one many) ": " (str/join ", " (take named tests))
                            (when (> n named) (str " and " (- n named) " more")))])))
          causes)))
