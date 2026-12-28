(ns murmuration.cbc.core-test
  "Tests of the derived plain reachability core, kept beside
  murmuration.graph and compared with it on ten thousand random graphs."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [murmuration.cbc.core :as cbc]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]
            [murmuration.edges :as edges])
  (:import [java.util Random]))

(defn- reference-reach
  "The specification, computed directly: a test t is selected when a path in
  edges leads from t to a changed subject, length zero included."
  [edges changed tests]
  (let [by-from (reduce (fn [m {:keys [from to]}]
                          (update m from (fnil conj #{}) to))
                        {} edges)
        reaches? (fn [start]
                   (loop [q [start] seen #{}]
                     (if (empty? q)
                       false
                       (let [x (peek q) q (pop q)]
                         (cond
                           (seen x) (recur q seen)
                           (contains? changed x) true
                           :else (recur (into q (get by-from x #{}))
                                        (conj seen x)))))))]
    (set (filter reaches? tests))))

(defn- mk [i kind]
  (subject/make {:id (str "s" i) :kind kind :lang "x"
                 :interface (str "i" i) :body (str "b" i)}))

(defn- random-plain
  "A graph with no star edge and no :bounds, fit for the plain specification.
  n subjects, tests-count tests, random edges (:on :body), random deltas."
  [^Random rng n tests-count]
  (let [ids (mapv #(str "s" %) (range n))
        test-ids (mapv #(str "s" (inc %)) (range tests-count))
        subjects (mapv (fn [id] (mk id (if (some #{id} test-ids) :test :definition)))
                       ids)
        es (vec (distinct (for [a ids b ids
                                :when (and (not= a b) (.nextBoolean rng))]
                            (edges/edge a b :uses :body))))
        changed (vec (distinct
                      (for [_ (range (inc (.nextInt rng 3)))]
                        (nth ids (.nextInt rng n)))))
        deltas (mapv (fn [id]
                       (if (.nextBoolean rng)
                         {:id id :old-body "a" :new-body "b"}
                         {:id id :old-body "same" :new-body "same"}))
                     changed)
        change {:rev 2 :deltas deltas}
        gr (edges/graph {:lang "x" :subjects subjects :tests test-ids
                         :edges es})]
    {:graph gr :change change :tests test-ids :ids ids}))

(deftest compare-with-murmuration-graph-on-ten-thousand-random-graphs
  (let [rng (Random. 20261227)
        cases (for [_ (range 10000)]
                (let [n (+ 2 (.nextInt rng 7))
                      tcount (min n (inc (.nextInt rng 3)))]
                  (random-plain rng n tcount)))]
    (doseq [{:keys [graph change tests ids] :as c} cases]
      (let [a (graph/select graph change tests)
            b (cbc/select graph change tests)
            ref-sel (reference-reach
                     (filter (fn [e] (not= "*" (:from e))) (:edges graph))
                     (set (keep (fn [d]
                                  (when (not= (:old-body d) (:new-body d))
                                    (:id d)))
                                (:deltas change)))
                     tests)]
        (is (= (:value a) b)
            (str "graph/select and cbc/select disagree on " (pr-str c)))
        (is (= ref-sel (:selected b))
            (str "cbc/select disagrees with the path specification on "
                 (pr-str c)))
        (is (= (set tests)
               (set/union (:selected b) (:skipped b))))
        (is (empty? (set/intersection (:selected b) (:skipped b))))))))

(deftest flag-selects-all-and-partition-holds
  (let [gr (edges/graph
            {:lang "x"
             :subjects [(mk "a" :definition) (mk "b" :test)]
             :tests ["b"]
             :edges [(edges/edge "b" "a" :uses :body)]})
        tests ["a" "b"]]
    (testing "flag: selected is T, skipped is empty"
      (is (= {:selected #{"a" "b"} :skipped #{} :unresolved #{}}
             (cbc/select gr {:rev 1 :deltas [] :affects-all? true} tests))))
    (testing "empty change: partition of T, no path"
      (let [r (cbc/select gr {:rev 1 :deltas []} tests)]
        (is (= #{"a" "b"} (:skipped r)))
        (is (= #{} (:selected r)))))))

(deftest monotonicity-laws
  (let [rng (Random. 991)]
    (doseq [_ (range 2000)]
      (let [n (+ 2 (.nextInt rng 6))
            {:keys [graph change tests ids]} (random-plain rng n 1)
            a (nth ids (.nextInt rng n))
            b (nth ids (.nextInt rng n))
            gr-more (if (= a b)
                      graph
                      (edges/graph (assoc graph :edges
                                          (conj (vec (:edges graph))
                                                (edges/edge a b :uses :body)))))
            sel (get (cbc/select graph change tests) :selected)
            sel-more (get (cbc/select gr-more change tests) :selected)]
        (is (set/subset? sel sel-more)
            "more edges never select fewer tests")
        (let [more-change (update change :deltas conj
                                  {:id (nth ids (.nextInt rng n))
                                   :old-body "a" :new-body "b"})
              sel-c (get (cbc/select graph more-change tests) :selected)]
          (is (set/subset? sel sel-c)
              "more changed subjects never select fewer tests"))))))
