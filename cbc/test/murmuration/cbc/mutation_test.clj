(ns murmuration.cbc.mutation-test
  "Deliberate breaks of the derived core in three places: each redefines a
  step of the derivation and shows the named kit side condition failing with
  a counterexample on the bounded domain, and the matching test of the plain
  core failing."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-domain.expr :as expr]
            [hive-domain.examples.refine :as rf]
            [murmuration.cbc.derive :as d]
            [murmuration.cbc.core :as cbc]))

(defn- counterexample
  "First state over the bit domain (and snapshot domain) where expression fails."
  [n expression]
  (let [vals (fn [x] (if (= "refine" (namespace x))
                       (range 0 (+ (* n (inc n)) n 1))
                       [0 1]))
        vars (expr/variables-in expression)
        states (reduce (fn [acc x]
                         (for [s acc v (vals x)] (assoc s x v)))
                       [{}] (sort vars))]
    (first (remove #(true? (expr/evaluate expression %)) states))))

(defn- failed-ids [n]
  (set (keep (fn [{:keys [id expression]}]
               (when (counterexample n expression) id))
             (rf/side-conditions (d/triple n)))))

(deftest break-1-setup-does-not-seed-changed-subjects
  (testing "setup with seen := 0: the set-up obligation fails at n=1"
    (with-redefs [d/setup-assign
                  (fn [n] (into {} (for [i (range n) p ["seen" "front"]]
                                     [(keyword (str p "_" i)) 0])))]
      (is (contains? (failed-ids 1) :refine/s.2.1.assign))))
  (testing "plain select seeded empty misses the zero-length path"
    (with-redefs [cbc/seed (fn [_] {:seen #{} :frontier #{}})]
      (is (= {:selected #{} :skipped #{:s0} :unresolved #{}}
             (cbc/select-plain {:edges [] :changed [:s0] :tests [:s0]
                                :flag? false}))))))

(deftest break-2-loop-step-drops-predecessors
  (testing "loop body that marks every subject seen at n=2: the loop invariant obligation fails (a subject seen without reaching C)"
    (with-redefs [d/body-assign
                  (fn [n] (into {} (for [i (range n) p ["seen" "front"]]
                                     [(keyword (str p "_" i)) 1])))]
      (let [scs (d/side-conditions 2)
            inv (first (filter #(= :refine/s.2.3.1.inv.assign (:id %)) scs))]
        (is (some? (counterexample 2 (:expression inv)))))))
  (testing "loop body that leaves the state unchanged fails the variant (termination) obligation at n=1"
    (with-redefs [d/body-assign
                  (fn [n] (into {} (for [i (range n) p ["seen" "front"]]
                                     [(keyword (str p "_" i))
                                      [:var (keyword (str p "_" i))]])))]
      (is (contains? (failed-ids 1) :refine/s.2.3.1.dec.assign))))
  (testing "plain select that takes one step only stops short of the path"
    (with-redefs [cbc/close (fn [by-to st]
                              (if (empty? (:frontier st)) st
                                  (cbc/loop-step by-to st)))]
      (let [r (cbc/select-plain
               {:edges [{:from :t :to :a} {:from :a :to :b}]
                :changed [:b] :tests [:t] :flag? false})]
        (is (= #{:t} (:skipped r)))))))

(deftest break-3-partition-selects-every-test
  (testing "partition that sets sel := 1 and skip := 0: the postcondition obligation fails at n=1"
    (with-redefs [d/partition-assign
                  (fn [n]
                    (into {} (concat
                              (for [i (range n)]
                                [(keyword (str "sel_" i)) 1])
                              (for [i (range n)]
                                [(keyword (str "skip_" i)) 0]))))]
      (is (contains? (failed-ids 1) :refine/s.2.3.3.assign))))
  (testing "plain select that selects everything skips nothing"
    (with-redefs [cbc/partition-tests (fn [_ ts] {:selected (set ts) :skipped #{}})]
      (is (= #{} (:skipped (cbc/select-plain
                            {:edges [] :changed [] :tests [:a] :flag? false})))))))
