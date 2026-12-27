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

(defn- edge-index
  "Incoming ordinary edges by :to (an edge to \"*\" is not indexed: it never
  carries a move onward). Each entry is [from on]."
  [edges]
  (reduce (fn [m e]
            (if (= "*" (:to e))
              m
              (update m (:to e) (fnil conj []) [(:from e) (:on e)])))
          {}
          edges))

(defn- delta-seeds
  "The affected and interface sets a change starts with, keeping only ids
  where (inside? id) is true."
  [change inside?]
  (reduce (fn [acc d]
            (let [{:keys [interface? body?]} (delta-moves d)]
              (cond-> acc
                (and (or interface? body?) (inside? (:id d)))
                (-> (update :affected conj (:id d))
                    (cond-> interface? (update :iface conj (:id d)))))))
          {:affected #{} :iface #{}}
          (:deltas change)))

(defn- walk-affected
  "The affected and interface sets reached from :affected and :iface,
  carrying the move over the indexed edges. A subject is expanded at most
  once as an interface move and once as a body move. A subject where
  (inside? id) is false is not a step: edges into it are not carried."
  [by-to affected iface inside?]
  (let [queue0 (reduce (fn [q id] (conj q [id (if (contains? iface id) :iface :body)]))
                       []
                       affected)]
    (loop [affected affected
           iface iface
           seen-body #{}
           seen-iface #{}
           queue (vec queue0)]
      (if (empty? queue)
        {:affected affected :iface iface}
        (let [[x level] (peek queue)
              queue (pop queue)
              incoming (get by-to x)]
          (cond
            (and (= :iface level) (not (contains? seen-iface x)))
            (let [seen-iface (conj seen-iface x)
                  [affected iface queue]
                  (reduce (fn [[aff ifc q] [from _on]]
                            (if-not (inside? from)
                              [aff ifc q]
                              (let [new-ifc? (not (contains? ifc from))
                                    new-aff? (not (contains? aff from))
                                    ifc' (if new-ifc? (conj ifc from) ifc)
                                    aff' (if new-aff? (conj aff from) aff)
                                    q' (cond-> q
                                         new-ifc? (conj [from :iface])
                                         (and new-aff? (not new-ifc?)) (conj [from :body]))]
                                [aff' ifc' q'])))
                          [affected iface queue]
                          incoming)]
              (recur affected iface seen-body seen-iface queue))

            (and (= :body level) (not (contains? seen-body x)))
            (let [seen-body (conj seen-body x)
                  x-iface? (contains? iface x)
                  [affected iface queue]
                  (reduce (fn [[aff ifc q] [from on]]
                            (if (and (= :body on) (inside? from))
                              (let [new-ifc? (and x-iface? (not (contains? ifc from)))
                                    new-aff? (not (contains? aff from))
                                    ifc' (if new-ifc? (conj ifc from) ifc)
                                    aff' (if new-aff? (conj aff from) aff)
                                    q' (cond-> q
                                         new-ifc? (conj [from :iface])
                                         (and new-aff? (not new-ifc?))
                                         (conj [from :body]))]
                                [aff' ifc' q'])
                              [aff ifc q]))
                          [affected iface queue]
                          incoming)]
              (recur affected iface seen-body seen-iface queue))

            :else (recur affected iface seen-body seen-iface queue)))))))

(defn impact
  "The subjects a change can move over the union of the edges of every graph
  given (old graph and new graph). Returns
  {:ids #{...} :affects-all? bool :reason nil-or-string}.

  A move keeps its kind through an :on :body edge and travels an
  :on :interface edge only as an interface move. Every edge to \"*\" puts its
  :from V in the always-moved set (the schema admits only V -> \"*\"
  :names-at-run-time; any other edge to \"*\" handed in is still treated the
  same, never dropped). An :affects-all edge \"*\" -> V makes a move of V
  select the whole domain. An empty change moves nothing.

  The edges are indexed once by :to and the move is carried by a frontier:
  each subject is expanded at most once as a body move and once as an
  interface move."
  [graphs change]
  (let [graphs (if (map? graphs) [graphs] graphs)
        union (vec (mapcat :edges graphs))
        all-ids (set (mapcat #(map :id (:subjects %)) graphs))
        whole (cond
                (:affects-all? change) "change marked affects-all"
                (some edges/affects-all? graphs) "graph marked affects-all"
                :else nil)
        by-to (edge-index union)
        always (set (for [e union
                          :when (and (= "*" (:to e))
                                     (not= "*" (:from e)))]
                      (:from e)))
        triggers (set (for [e union
                            :when (and (= :affects-all (:kind e))
                                       (= "*" (:from e)))]
                        (:to e)))
        initial (delta-seeds change (constantly true))]
    (cond
      whole
      {:ids all-ids :affects-all? true :reason whole}

      (empty? (:affected initial))
      {:ids #{} :affects-all? false :reason nil}

      :else
      (let [final (walk-affected by-to
                                 (into (:affected initial) always)
                                 (into (:iface initial) always)
                                 (constantly true))
            displaced (:affected final)]
        (if (some displaced triggers)
          {:ids all-ids :affects-all? true :reason "affects-all trigger moved"}
          {:ids displaced :affects-all? false :reason nil})))))

(defn- subject-modules
  "id -> set of :module of that subject in any graph (an id may have a
  different module in the old and the new graph). An id no graph describes,
  or whose subject has no :module, is absent."
  [graphs]
  (reduce (fn [m gr]
            (reduce (fn [m s]
                      (if-let [mod (:module s)]
                        (update m (:id s) (fnil conj #{}) mod)
                        m))
                    m
                    (:subjects gr)))
          {}
          graphs))

(defn- module-bounds
  "The bound of every module that has one: module -> set of modules a test of
  that module can run. A module is always inside its own bound. With several
  graphs the bound of a module is the union of its bounds in the graphs that
  bound it; when a graph has tests of the module and no bound for it, the
  module has no bound. `modules` says which modules a test id has in the
  graphs (nil when no graph describes it)."
  [graphs modules]
  (let [graphs (if (map? graphs) [graphs] graphs)
        has-bound (set (mapcat #(keys (:bounds %)) graphs))
        tested-unbounded (set (for [gr graphs
                                    id (edges/test-ids gr)
                                    m (get modules id)
                                    :when (not (contains? (:bounds gr) m))]
                                m))]
    (into {}
          (for [m has-bound
                :when (not (contains? tested-unbounded m))]
            [m (into #{m} (mapcat #(get (:bounds %) m)) graphs)]))))

(defn- id-bound
  "The bound that applies to `id`, a set of modules, or nil when there is
  none: nil when the id has no module; when every module the id has is
  bounded, the union of their bounds; when any of its modules has no bound,
  no bound."
  [bounds modules id]
  (when-let [ms (get modules id)]
    (let [bs (map #(get bounds %) ms)]
      (when (every? some? bs)
        (into #{} (mapcat identity bs))))))

(defn- inside-for
  "Predicate: id is inside the bound. An id whose modules are all known and
  none of them is in the bound is outside (an id with modules in several
  graphs is inside when any of its modules is in the bound); one without
  :module, or an id no graph describes, is always inside. nil bound means no
  bound."
  [modules bound]
  (if (nil? bound)
    (constantly true)
    (fn [id]
      (let [ms (get modules id)]
        (or (nil? ms) (boolean (some #(contains? bound %) ms)))))))

(defn- bounded-displaced
  "The subjects the change displaces over the indexed edges when the walk
  stays inside `bound` (a set of modules): a subject outside the bound is
  neither a start nor a step. When the change moves anything at all
  (`moves?`), the walk starts with the deltas inside the bound plus every
  always-moved (uncertain lookup) subject inside the bound, also when no
  delta lies inside it: an uncertain lookup is moved by every change that
  moves anything. An empty change moves nothing."
  [by-to always change modules bound moves?]
  (if-not moves?
    #{}
    (let [inside? (inside-for modules bound)
          initial (delta-seeds change inside?)
          always-inside (into #{} (filter inside?) always)
          affected0 (into (:affected initial) always-inside)]
      (if (empty? affected0)
        #{}
        (let [iface0 (into (:iface initial) always-inside)
              final (walk-affected by-to affected0 iface0 inside?)]
          (:affected final))))))

(defn explainer
  "A function of a subject id answering the shortest path `why` answers for
  that id, for one change over `graphs`. Everything that depends only on the
  graphs and the change (the impact, the modules and bounds, the incoming
  edges, the deltas) is computed once here, so a caller explaining many
  tests (a plan of 1,000 selected tests) does not recompute it for each.

  One path is kept per state [id interface-seen?] in a level: a state reached
  again in the same level is not expanded twice, so the frontier cannot grow
  with the number of paths to one state."
  [graphs change]
  (let [graphs (if (map? graphs) [graphs] graphs)
        imp (impact graphs change)
        nothing? (or (:affects-all? imp) (empty? (:ids imp)))
        modules (when-not nothing? (subject-modules graphs))
        bounds (when-not nothing? (module-bounds graphs modules))
        union (when-not nothing? (vec (mapcat :edges graphs)))
        by-from (when-not nothing? (group-by :from union))
        always (when-not nothing? (set (for [e union
                                             :when (and (= "*" (:to e))
                                                        (not= "*" (:from e)))]
                                         (:from e))))
        deltas (when-not nothing? (group-by :id (:deltas change)))
        goal (fn [x iface-seen?]
               (cond
                 (contains? always x) :always
                 (some (fn [d]
                         (let [{:keys [interface? body?]} (delta-moves d)]
                           (or interface? (and body? (not iface-seen?)))))
                       (get deltas x)) :delta))]
    (fn [id]
      (when-not nothing?
        (let [bound (id-bound bounds modules id)
              inside? (inside-for modules bound)]
          (when (inside? id)
            (loop [frontier [[[id] false]]
                   seen #{[id false]}]
              (when (seq frontier)
                (let [answer (some (fn [[path iface-seen?]]
                                     (let [g (goal (peek path) iface-seen?)]
                                       (when g
                                         (if (= :always g) (conj path "*") path))))
                                   frontier)]
                  (if (some? answer)
                    answer
                    (let [[steps in-level]
                          (reduce
                           (fn [[steps in-level] [path iface-seen?]]
                             (reduce
                              (fn [[steps in-level] e]
                                (let [t (:to e)
                                      f? (or iface-seen? (= :interface (:on e)))
                                      st [t f?]]
                                  (if (and (not= "*" t)
                                           (inside? t)
                                           (not (contains? seen st))
                                           (not (contains? in-level st)))
                                    [(conj steps [(conj path t) f?])
                                     (conj in-level st)]
                                    [steps in-level])))
                              [steps in-level]
                              (by-from (peek path))))
                           [[] #{}]
                           frontier)]
                      (recur steps (into seen in-level)))))))))))))

(defn why
  "A shortest path of ids from `id` to something the change moved, over the
  edges of every graph given: [id ... moved], [id ... \"*\"] when an
  unresolved lookup on the way is moved by every change, or nil when there is
  none. An explanation for a person; `impact` decides.

  The path agrees with `select`: it carries the move the way `impact` does,
  so an :on :interface edge counts only for a delta whose interface text
  moved, and a delta whose old and new text are equal moves nothing. A change
  that moves nothing gives nil. When everything is selected (an affects-all
  mark, graph or trigger) why answers nil: the reason is in the plan's
  :all?.

  When `id` is a test of a bounded module the path stays inside the same
  bound `select` uses (the union of the module's bounds in the graphs that
  bound it, the module always inside its own bound, no bound when a graph has
  tests of the module and no bound for it): a subject outside the bound is
  neither a start nor a step, so why never explains a selection by a path
  that does not count.

  `explainer` is the same answer for many ids of one change, computed once."
  [graphs change id]
  ((explainer graphs change) id))

(defn select
  "Which test subject ids are selected for a change given the graphs (old and
  new) and all test subject ids. Answer value:
  {:selected #{...} :skipped #{...} :unresolved #{}} with strength :assumed:
  the answer rests on the declared edge kinds and the adapter's word that its
  graph is complete. Never says safe.

  A graph's optional :bounds maps a module to the modules a test of it can
  run. For a test of a bounded module the walk stays inside the bound: a
  subject whose modules are all known and none of them is in the bound is
  neither a start nor a step for that test. A subject without :module, or an
  id no graph describes, is always inside. Uncertain lookups (an edge to
  \"*\") inside the bound are moved by every change that moves anything, also
  one outside the bound; an uncertain lookup outside the bound does not move
  the test. Affects-all marks and triggers still select all, decided before
  the bounds.

  With several graphs the bound of a module is the union of its bounds; a
  module is always inside its own bound; an id whose module differs between
  the graphs is inside when any of its modules is in the bound; a graph with
  tests of the module and no bound for it means no bound.

  Bounds are walked only for modules that have a test the unbounded walk
  selected."
  [graphs change test-ids]
  (let [graphs (if (map? graphs) [graphs] graphs)
        test-ids (set test-ids)
        imp (impact graphs change)
        modules (subject-modules graphs)
        bounds (module-bounds graphs modules)
        selected (if (:affects-all? imp)
                   test-ids
                   (let [affected (:ids imp)
                         unbounded-selected (filterv #(contains? affected %) test-ids)
                         t-bound (into {}
                                       (map (fn [t] [t (id-bound bounds modules t)]))
                                       unbounded-selected)
                         union (vec (mapcat :edges graphs))
                         by-to (edge-index union)
                         always (set (for [e union
                                           :when (and (= "*" (:to e))
                                                      (not= "*" (:from e)))]
                                       (:from e)))
                         moves? (boolean (seq affected))
                         by-bound (reduce (fn [m t]
                                            (let [b (t-bound t)]
                                              (if (some? b)
                                                (update m b (fnil conj []) t)
                                                m)))
                                          {}
                                          unbounded-selected)
                         bounded-by-bound
                         (into {}
                               (for [[bound ts] by-bound]
                                 [bound (bounded-displaced by-to always change modules bound moves?)]))]
                     (into #{}
                           (keep (fn [t]
                                   (let [bound (t-bound t)]
                                     (when (or (nil? bound)
                                               (contains? (get bounded-by-bound bound) t))
                                       t))))
                           unbounded-selected)))]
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
                             "affects-all covers unanalysed files, runner and tool configuration, and the JDK"
                             "a test of a bounded module runs only the modules its bound lists"]}
     :supports (vec (sort (map :id (:deltas change))))}))
