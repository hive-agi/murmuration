(ns murmuration.graph
  "Impact and selection over a neutral subject graph. Pure cljc, no language
  concept.

  An edge :from -> :to means :from depends on :to, so a move of :to can move
  :from. A move has a kind, :interface or :body, and keeps it while it
  travels:
    - an :on :body edge carries a move of either kind, unchanged;
    - an :on :interface edge carries an interface move only, as an interface
      move.
  An interface mover thus reaches its dependents over both edge kinds; a
  body-only mover reaches them over :on :body edges only.

  Fail-open forms, one meaning each:
    - the whole domain is unresolved (a change marked :affects-all?, a graph
      marked :affects-all? or carrying :unresolved, a file the adapter could
      not analyse): everything is selected;
    - the edge V -> \"*\" :names-at-run-time (an unresolved lookup): V is
      moved by every change, with its dependents, nothing more;
    - the edge \"*\" -> V :affects-all: a move of V selects the whole domain.
  An empty change (no deltas, or every delta with equal old and new text)
  moves nothing, not even an always-moved subject (law P5)."
  (:require [murmuration.edges :as edges]))

(defn- delta-moves
  "What a delta moves: {:interface? bool :body? bool}. A delta with neither
  old nor new text is treated as moving both; a delta whose old and new text
  are equal moves nothing."
  [d]
  (let [has-i (or (contains? d :old-interface) (contains? d :new-interface))
        has-b (or (contains? d :old-body) (contains? d :new-body))]
    (if-not (or has-i has-b)
      {:interface? true :body? true}
      {:interface? (and has-i (not= (:old-interface d) (:new-interface d)))
       :body? (and has-b (not= (:old-body d) (:new-body d)))})))

(defn impact
  "The subjects a change can move over the union of the edges of every graph
  given (old graph and new graph). Returns
  {:ids #{...} :affects-all? bool :reason nil-or-string}.

  A move keeps its kind through an :on :body edge and travels an
  :on :interface edge only as an interface move. Every edge to \"*\" puts its
  :from V in the always-moved set (the schema admits only V -> \"*\"
  :names-at-run-time; any other edge to \"*\" handed in is still treated the
  same, never dropped). An :affects-all edge \"*\" -> V makes a move of V
  select the whole domain. An empty change moves nothing."
  [graphs change]
  (let [graphs (if (map? graphs) [graphs] graphs)
        union (vec (mapcat :edges graphs))
        all-ids (set (mapcat #(map :id (:subjects %)) graphs))
        whole (cond
                (:affects-all? change) "change marked affects-all"
                (some edges/affects-all? graphs) "graph marked affects-all"
                :else nil)
        by-to (reduce (fn [m e]
                        (if (= "*" (:to e))
                          m
                          (update m (:to e) (fnil conj []) e)))
                      {} union)
        always (set (for [e union
                          :when (and (= "*" (:to e))
                                     (not= "*" (:from e)))]
                      (:from e)))
        triggers (set (for [e union
                            :when (and (= :affects-all (:kind e))
                                       (= "*" (:from e)))]
                        (:to e)))
        initial (reduce (fn [acc d]
                          (let [{:keys [interface? body?]} (delta-moves d)]
                            (cond-> acc
                              (or interface? body?)
                              (-> (update :affected conj (:id d))
                                  (cond-> interface? (update :iface conj (:id d)))))))
                        {:affected #{} :iface #{}}
                        (:deltas change))]
    (cond
      whole
      {:ids all-ids :affects-all? true :reason whole}

      (empty? (:affected initial))
      {:ids #{} :affects-all? false :reason nil}

      :else
      (let [start {:affected (into (:affected initial) always)
                   :iface (into (:iface initial) always)}
            step (fn [{:keys [affected iface]}]
                   (let [body-adds (for [x affected
                                         e (by-to x)
                                         :when (= :body (:on e))]
                                     [(:from e) (contains? iface x)])
                         iface-adds (for [x iface
                                          e (by-to x)]
                                      [(:from e) true])
                         all-adds (concat body-adds iface-adds)
                         new-iface (into iface
                                         (keep (fn [[id via-iface?]]
                                                 (when (and via-iface?
                                                            (not (contains? iface id)))
                                                   id))
                                               all-adds))
                         new-affected (into affected (map first all-adds))]
                     (when (or (not= new-affected affected)
                               (not= new-iface iface))
                       {:affected new-affected :iface new-iface})))
            final (loop [state start]
                    (if-let [next (step state)]
                      (recur next)
                      state))
            displaced (:affected final)]
        (if (some displaced triggers)
          {:ids all-ids :affects-all? true :reason "affects-all trigger moved"}
          {:ids displaced :affects-all? false :reason nil})))))

(defn why
  "A shortest path of ids from `id` to something the change moved, over the
  edges of every graph given: [id ... moved], or [id ... \"*\"] when an
  unresolved lookup on the way is moved by every change. nil when there is
  none. An explanation for a person; `impact` decides."
  [graphs change id]
  (let [graphs (if (map? graphs) [graphs] graphs)
        by-from (group-by :from (mapcat :edges graphs))
        goal? (conj (set (map :id (:deltas change))) "*")]
    (loop [frontier [[id]] seen #{id}]
      (when (seq frontier)
        (or (first (filter (comp goal? peek) frontier))
            (let [steps (for [path frontier
                              e (by-from (peek path))
                              :when (not (seen (:to e)))]
                          (conj path (:to e)))
                  fresh (vals (reduce (fn [m p] (if (m (peek p)) m (assoc m (peek p) p)))
                                      {} steps))]
              (recur fresh (into seen (map peek) fresh))))))))

(defn select
  "Which test subject ids are selected for a change given the graphs (old and
  new) and all test subject ids. Answer value:
  {:selected #{...} :skipped #{...} :unresolved #{}} with strength :assumed:
  the answer rests on the declared edge kinds and the adapter's word that its
  graph is complete. Never says safe."
  [graphs change test-ids]
  (let [test-ids (set test-ids)
        imp (impact graphs change)
        selected (if (:affects-all? imp)
                   test-ids
                   (set (filter (:ids imp) test-ids)))]
    {:value {:selected selected
             :skipped (into #{} (remove selected test-ids))
             :unresolved #{}}
     :strength :assumed
     :witness {:kind :analysis
               :affects-all? (boolean (:affects-all? imp))
               :reason (:reason imp)
               :assumptions ["a change moves the subjects its delta names"
                             "a delta with equal old and new text moves nothing"
                             "an unresolved lookup moves its subject on every change that moves anything"
                             "affects-all covers unanalysed files, runner and tool configuration, and the JDK"]}
     :supports (vec (sort (map :id (:deltas change))))}))
