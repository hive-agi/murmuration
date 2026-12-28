(ns murmuration.cbc.derive
  "The CbC derivation side of the plain reachability core, for a fixed number
  n of labelled subjects, in the published CbC kit
  (io.github.hive-agi/hive-domain).

  The kit's Expr has no sets, no relations and no dynamic indexing, so the
  unbounded specification cannot be written in it. What CAN be written, for a
  fixed n, is the finite encoding of the same specification:

    inputs   e_i_j (edge i -> j), c_i (changed), t_i (test), a (flag)
    state    seen_i, front_i, sel_i, skip_i
    all bits are integers 0/1, and every formula below is expanded over n
    statically, because Expr's bounded quantifier `[:every [:j 0 n] ...]`
    cannot index a variable by the bound.

  Derivation, each step a triple with side conditions:
    1. split on the flag a (case);
    2. set up: seen := C, front := C;
    3. one loop: take x from the frontier, add its unseen predecessors to
       seen and frontier;
    4. partition T by seen.

  Postcondition, in Expr data, writes the partition and the two laws of the
  specification without set notation:
    sel_i -> t_i,  skip_i -> t_i,  not (sel_i and skip_i),  t_i -> sel_i or skip_i
    a = 1 -> t_i -> sel_i and skip_i = 0
    a = 0 and sel_i -> t_i and reach_i
    a = 0 and t_i and reach_i -> sel_i;  a = 0 and t_i and not reach_i -> skip_i

  This namespace is loaded with the :cbc alias; the library itself (src/)
  never requires it."
  (:require [hive-domain.examples.refine :as rf]
            [hive-domain.expr :as expr]
            [hive-domain.refine.lower :as lower]))

(defn v [x] [:var x])

(defn conj* [& xs]
  (let [xs (vec (remove #{true} xs))]
    (cond (empty? xs) true
          (= 1 (count xs)) (first xs)
          :else (into [:and] xs))))

(defn disj* [& xs]
  (let [xs (vec (remove #{false} xs))]
    (cond (empty? xs) false
          (= 1 (count xs)) (first xs)
          :else (into [:or] xs))))

(defn implies [a b] (if (true? a) b [:implies a b]))

(defn is-one [x] [:= (v x) 1])

(defn is-zero [x] [:= (v x) 0])

(defn bit? [x] [:and [:>= (v x) 0] [:<= (v x) 1]])

(defn edge-name [i j] (keyword (str "e_" i "_" j)))

(defn names [prefix n] (mapv #(keyword (str prefix "_" %)) (range n)))

(defn input-vars [n]
  (vec (concat [:a]
               (names "c" n)
               (names "t" n)
               (for [i (range n) j (range n)] (edge-name i j)))))

(defn state-vars [n]
  (vec (concat (names "seen" n)
               (names "front" n)
               (names "sel" n)
               (names "skip" n))))

(defn pre-expr [n]
  (apply conj* (mapv bit? (input-vars n))))

(defn reach-expr
  "R_k(i): a path of length at most k from i to a changed subject."
  [n i]
  (let [rec (fn rec [k idx]
              (let [base (is-one (keyword (str "c_" idx)))]
                (if (zero? k)
                  base
                  (apply disj* base
                         (mapv (fn [j]
                                 (conj* (is-one (edge-name idx j))
                                        (rec (dec k) j)))
                               (range n))))))]
    (rec (dec n) i)))

(defn invariant-expr [n]
  (apply conj*
         (concat
          [(is-zero :a)]
          (mapcat
           (fn [i]
             [(implies (is-one (keyword (str "c_" i)))
                       (is-one (keyword (str "seen_" i))))
              (implies (is-one (keyword (str "front_" i)))
                       (is-one (keyword (str "seen_" i))))
              (implies (is-one (keyword (str "seen_" i)))
                       (reach-expr n i))])
           (range n))
          (for [j (range n) i (range n)]
            (implies (conj* (is-one (keyword (str "seen_" j)))
                            (is-zero (keyword (str "front_" j)))
                            (is-one (edge-name i j)))
                     (is-one (keyword (str "seen_" i)))))
          (mapv bit? (names "seen" n))
          (mapv bit? (names "front" n)))))

(defn guard-expr [n]
  (apply disj* (mapv #(is-one (keyword (str "front_" %))) (range n))))

(defn sum-bits [vars]
  (let [exprs (mapv v vars)]
    (if (= 1 (count exprs))
      (first exprs)
      (into [:+ ] exprs))))

(defn variant-expr [n]
  (let [sum-seen (sum-bits (names "seen" n))
        sum-front (sum-bits (names "front" n))]
    [:+ [:* [:- n sum-seen] (inc n)] sum-front]))

(defn xsel-expr
  "The least index whose frontier bit is 1, as nested :if."
  [n]
  (letfn [(go [i]
            (if (= i (dec n))
              i
              [:if (is-one (keyword (str "front_" i)))
               i
               (go (inc i))]))]
    (go 0)))

(defn pred-bit-expr
  "The bit e_j_xsel: the edge from j to the chosen frontier member."
  [n j]
  (letfn [(go [k]
            (let [xsel (xsel-expr n)]
              (if (= k (dec n))
                (v (edge-name j k))
                [:if [:= xsel k]
                 (v (edge-name j k))
                 (go (inc k))])))]
    (if (= n 1)
      (v (edge-name j 0))
      (go 0))))

(defn body-assign [n]
  (let [xsel (xsel-expr n)]
    (into {}
          (concat
           (for [j (range n)]
             [(keyword (str "seen_" j))
              [:if (is-one (keyword (str "seen_" j)))
               1
               (pred-bit-expr n j)]])
           (for [j (range n)]
             [(keyword (str "front_" j))
              [:if [:= j xsel]
               0
               [:if (is-one (keyword (str "front_" j)))
                1
                [:if [:and (is-zero (keyword (str "seen_" j)))
                      [:= (pred-bit-expr n j) 1]]
                 1 0]]]])))))

(defn setup-assign [n]
  (into {}
        (for [i (range n)
              p ["seen" "front"]]
          [(keyword (str p "_" i)) (v (keyword (str "c_" i)))])))

(defn partition-both [n]
  (into {}
        (for [i (range n)]
          [(keyword (str "sel_" i))
           [:if (conj* (is-one (keyword (str "t_" i)))
                       (is-one (keyword (str "seen_" i))))
            1 0]])))

(defn skip-partition-assign [n]
  (into {}
        (for [i (range n)]
          [(keyword (str "skip_" i))
           [:if (conj* (is-one (keyword (str "t_" i)))
                       (is-zero (keyword (str "seen_" i))))
            1 0]])))

(defn partition-assign [n]
  (merge (partition-both n) (skip-partition-assign n)))

(defn flag-assign [n]
  (into {}
        (for [i (range n)]
          [(keyword (str "sel_" i)) (v (keyword (str "t_" i)))])))

(defn skip-zero-assign [n]
  (into {}
        (for [i (range n)]
          [(keyword (str "skip_" i)) 0])))

(defn post-expr [n]
  (apply conj*
         (for [i (range n)]
           (let [t (is-one (keyword (str "t_" i)))
                 sel (is-one (keyword (str "sel_" i)))
                 skip (is-one (keyword (str "skip_" i)))
                 reach (reach-expr n i)]
             (conj*
              (implies sel t)
              (implies skip t)
              (implies (conj* sel skip) false)
              (implies t (disj* sel skip))
              (implies (conj* (is-one :a) t) sel)
              (implies (conj* (is-one :a) skip) false)
              (implies (conj* (is-zero :a) sel) (conj* t reach))
              (implies (conj* (is-zero :a) skip) (conj* t [:not reach]))
              (implies (conj* (is-zero :a) t reach) sel)
              (implies (conj* (is-zero :a) t [:not reach]) skip))))))

(defn result-expr [n]
  (let [terms (concat
               (for [i (range n)]
                 [:* (v (keyword (str "sel_" i))) (bit-shift-left 1 i)])
               (for [i (range n)]
                 [:* (v (keyword (str "skip_" i))) (bit-shift-left 1 (+ n i))]))]
    (if (= 1 (count terms))
      (first terms)
      (into [:+ ] terms))))

(defn triple
  "The refinement tree of the plain select for n labelled subjects. Each
  derivation step is a rule application of the kit: a case splits on the
  flag, a seq splits the a=0 branch at the loop invariant, an assign sets up
  and partitions, and a loop with invariant and variant carries the walk."
  [n]
  (let [inv (invariant-expr n)
        guard (guard-expr n)
        loop [:loop {:guard guard
                     :inv inv
                     :variant (variant-expr n)
                     :body [:assign (body-assign n)]}]
        flag-branch [:assign (merge (flag-assign n) (skip-zero-assign n))]
        plain-branch [:seq
                      [:assign (setup-assign n)]
                      inv
                      [:seq loop
                       (conj* inv [:not guard])
                       [:assign (partition-assign n)]]]]
    {:pre (pre-expr n)
     :post (post-expr n)
     :frame (set (state-vars n))
     :stmt [:case [[:= (v :a) 1] flag-branch]
            [[:not [:= (v :a) 1]] plain-branch]]
     :result (result-expr n)}))

(defn values-for
  "The bounded domain of a variable for triple n: bits are [0 1], the loop
  variant snapshot ranges over 0..max."
  [n]
  (let [bits (set (concat (input-vars n) (state-vars n)))
        vmax (+ (* n (inc n)) n)]
    (fn [x]
      (cond
        (= "refine" (namespace x)) (vec (range 0 (inc vmax)))
        (contains? bits x) [0 1]
        :else nil))))

(defn domain-spec [n]
  {:types {:cbc/bit {:schema [:int {:min 0 :max 1}]}}
   :vars (into {} (map (fn [x] [x :cbc/bit]))
                (concat (input-vars n) (state-vars n)))})

(defn side-conditions [n]
  (rf/side-conditions (triple n)))

(defn condition-summary [n]
  (mapv (fn [c]
          (cond-> (select-keys c [:id :rule :path])
            (:refusal c) (assoc :refusal (:refusal c))))
        (side-conditions n)))

(defn bounded-check
  "Evaluate every side condition over the whole finite domain for n with the
  kit's own evaluator. Returns {:condition-count :valuations :failed}, where
  :valuations counts each valuation of each condition."
  [n]
  (let [dom (values-for n)
        states-for (fn [vars]
                     (reduce (fn [acc x]
                               (for [s acc d (dom x)] (assoc s x d)))
                             [{}]
                             (sort vars)))
        checked (mapv (fn [{:keys [id rule path expression]}]
                        (let [vars (expr/variables-in expression)
                              states (states-for vars)
                              bad (first (remove #(true? (expr/evaluate expression %))
                                                 states))]
                          {:id id :rule rule :path path
                           :vars (vec vars)
                           :valuations (count states)
                           :counterexample bad}))
                      (side-conditions n))]
    {:condition-count (count checked)
     :valuations (reduce + 0 (map :valuations checked))
     :failed (vec (filter :counterexample checked))
     :conditions (mapv #(dissoc % :counterexample) checked)}))

(defn expansion
  "The kit's lowering form of the triple for n, with its stamps."
  [sym n]
  (lower/expansion sym (triple n)
                   {:values (values-for n)
                    :require-stamp :unproven
                    :domain (domain-spec n)}))
