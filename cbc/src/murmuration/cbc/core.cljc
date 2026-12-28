(ns murmuration.cbc.core
  "The plain reachability core of select, derived by refinement from the
  specification of the card.

  Specification, before any code:
    Given tests T, subjects S, changed subjects C, edges E (old and new
    edges together), and a flag a: something changed that no edge shows.
    After:
      - selected and skipped share nothing and together are T;
      - when a is set, selected is T;
      - otherwise a test t is selected exactly when a path in E leads from t
        to a member of C, a path of length zero included.

  Derivation (each step a triple with its side conditions, fixed-n form in
  murmuration.cbc.derive):
    1. split on the flag a;
    2. set up: seen = C, frontier = C;
    3. one loop: take one x from the frontier, add its unseen predecessors to
       seen and to the frontier;
    4. partition T by seen.

  Loop invariant (murmuration.cbc.derive/invariant states it in Expr):
    I1 C is inside seen;
    I2 frontier is inside seen;
    I3 everything in seen reaches C (a path of length at most |S|-1);
    I4 every predecessor of a member of seen that is not in the frontier is
       in seen.
  Variant: the pair (|S \\ seen|, |frontier|) in dictionary order; the scalar
  encoding used for fixed n is (n - |seen|)(n+1) + |frontier|.

  This namespace is plain cljc and requires no CbC kit; it is the derived
  core kept beside murmuration.graph, never replacing it."
  (:require [clojure.set :as set]))

(defn incoming
  "Map target -> set of sources, from edges {:from :to} (or any maps with
  :from and :to). Edges touching \"*\" are not part of the plain core."
  [edges]
  (reduce (fn [m {:keys [from to]}]
            (if (or (= "*" from) (= "*" to))
              m
              (update m to (fnil conj #{}) from)))
          {}
          edges))

(defn seed
  "Setup: seen starts as C, frontier starts as C."
  [changed]
  {:seen (set changed) :frontier (set changed)})

(defn loop-step
  "Take one x from the frontier, add its unseen predecessors to seen and to
  the frontier. Returns state and whether the frontier is now empty."
  [by-to {:keys [seen frontier]}]
  (let [x (first frontier)
        frontier (disj frontier x)
        preds (get by-to x #{})
        fresh (remove seen preds)
        seen' (into seen fresh)
        frontier' (into frontier fresh)]
    {:seen seen' :frontier frontier'}))

(defn close
  "The loop: while the frontier is non-empty, one step. Each iteration removes
  one frontier member and adds only previously unseen predecessors, so the
  pair (|S \\ seen|, |frontier|) falls in dictionary order."
  [by-to state]
  (loop [state state]
    (if (empty? (:frontier state))
      state
      (recur (loop-step by-to state)))))

(defn partition-tests
  "Partition T by membership in seen: selected = T ∩ seen, skipped = T \\ seen."
  [seen tests]
  (let [tests (set tests)
        selected (set/intersection tests (set seen))]
    {:selected selected
     :skipped (set/difference tests selected)}))

(defn select-plain
  "The derived plain select over explicit plain inputs:
    :edges     maps with :from and :to (an edge :from -> :to means :from
               depends on :to)
    :changed   the changed subjects C
    :tests     the tests T (a collection of ids)
    :flag?     something changed that no edge shows
  Returns {:selected #{} :skipped #{} :unresolved #{}}."
  [{:keys [edges changed tests flag?]}]
  (let [tests (set tests)]
    (if flag?
      {:selected tests :skipped #{} :unresolved #{}}
      (let [by-to (incoming edges)
            final (close by-to (seed changed))
            {:keys [selected skipped]} (partition-tests (:seen final) tests)]
        {:selected selected :skipped skipped :unresolved #{}}))))

(defn- delta-moves?
  "Whether a delta moves: a delta with neither old nor new text moves; a
  delta whose old and new text are equal moves nothing. Plain core ignores
  the kind of move."
  [d]
  (let [has-i (or (contains? d :old-interface) (contains? d :new-interface))
        has-b (or (contains? d :old-body) (contains? d :new-body))]
    (if-not (or has-i has-b)
      true
      (or (and has-i (not= (:old-interface d) (:new-interface d)))
          (and has-b (not= (:old-body d) (:new-body d)))))))

(defn select
  "Plain select over murmuration-shaped graphs and a change, for graphs whose
  reachability is the plain specification: every edge is an ordinary edge
  (no \"*\" form), no :bounds are used, and no move kind is distinguished
  (callers compare it with murmuration.graph/select on plain graphs).

  Returns the value map of murmuration.graph/select:
  {:selected #{...} :skipped #{...} :unresolved #{}}."
  [graphs change test-ids]
  (let [graphs (if (map? graphs) [graphs] graphs)
        edges (vec (mapcat :edges graphs))
        changed (set (keep (fn [d] (when (delta-moves? d) (:id d)))
                           (:deltas change)))
        flag? (boolean (or (:affects-all? change)
                           (some #(or (:affects-all? %)
                                      (seq (:unresolved %)))
                                 graphs)))]
    (select-plain {:edges edges
                   :changed changed
                   :tests test-ids
                   :flag? flag?})))
