(ns murmuration.bounds-laws-test
  "Laws of bounded selection as properties on small random graphs. Bounds
  always hold the test's own module, edges to \"*\" are frequent, deltas may
  lie outside the bound, and a scenario has one or two graphs (revisions)."
  (:require [clojure.set :as set]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]
            [clojure.test :refer [deftest is testing]]
            [murmuration.impact-walk-test :as impact-walk]))

(def ^:private fixed-ids ["a" "b" "c" "d" "t1-test" "t2-test"])
(def ^:private id-set (gen/elements fixed-ids))
(def ^:private mod-set (gen/elements ["m1" "m2" "m3" "t1" "t2" nil]))

(defn- edge-map [e]
  (let [[from to kind on] e] (edges/edge from to kind on)))

(defn- make-subject [id module]
  (subject/make {:id id
                 :kind (if (.endsWith ^String id "-test") :test :definition)
                 :lang "x"
                 :module module
                 :interface id :body id}))

(defn- build-graph
  "Build a graph from module-of (id -> module or nil), edge specs and bounds."
  [module-of edge-specs bounds]
  (let [gr (edges/graph
            {:lang "x"
             :subjects (mapv (fn [id] (make-subject id (get module-of id))) fixed-ids)
             :tests (filterv #(.endsWith ^String % "-test") fixed-ids)
             :edges (mapv edge-map (filter (fn [[f t _ _]] (not= f t))
                                           (vec (distinct edge-specs))))
             :bounds bounds})]
    (assert (edges/valid-graph? gr) (str "generated graph invalid: " (pr-str gr)))
    gr))

(def ^:private gen-ordinary-edge
  (gen/tuple id-set id-set
             (gen/elements [:uses :requires :reads-resource])
             (gen/elements [:body :interface])))

(def ^:private gen-star-edge
  (gen/one-of
   [(gen/tuple id-set (gen/return "*") (gen/return :names-at-run-time)
               (gen/elements [:body :interface]))
    (gen/tuple (gen/return "*") id-set (gen/return :affects-all)
               (gen/elements [:body :interface]))]))

(def ^:private gen-edge-spec
  "More edges to \"*\" than an ordinary random draw would give."
  (gen/frequency [[2 gen-ordinary-edge] [1 gen-star-edge] [1 gen-star-edge]]))

(def ^:private gen-bounds-entries
  (gen/vector
   (gen/tuple (gen/elements ["t1" "t2" "m1" "m2" "m3"])
              (gen/vector (gen/elements ["m1" "m2" "m3" "t1" "t2"]) 0 3))
   0 5))

(def ^:private gen-one-graph
  (gen/fmap
   (fn [[mods edge-specs bounds-entries]]
     (let [module-of (zipmap fixed-ids mods)
           bounds (into {}
                        (for [[k ms] bounds-entries]
                          [k (vec (distinct ms))]))]
       (build-graph module-of edge-specs bounds)))
   (gen/tuple (gen/vector mod-set (count fixed-ids))
              (gen/vector gen-edge-spec 0 12)
              gen-bounds-entries)))

(def gen-scenario
  "One graph, or an old and a new revision of it."
  (gen/fmap (fn [[a b two?]] {:graphs (if two? [a b] [a])})
            (gen/tuple gen-one-graph gen-one-graph gen/boolean)))

(def ^:private gen-change
  (gen/fmap (fn [[ids aa?]]
              (cond-> {:rev 1
                       :deltas (mapv (fn [id] {:id id :old-body "a" :new-body "b"}) ids)}
                aa? (assoc :affects-all? true)))
            (gen/tuple (gen/vector id-set 1 3) gen/boolean)))

(defn- selected
  "The selected test ids of a scenario for a change."
  [graphs change tests]
  (get-in (graph/select graphs change tests) [:value :selected]))

(defn- scenario-tests [graphs]
  (vec (distinct (mapcat edges/test-ids graphs))))

(defn- module-of-graphs
  "id -> set of modules the id has across the graphs."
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

(defn- effective-bounds
  "module -> effective bound set: the union of its bounds in the graphs that
  bound it plus itself, and no entry when a graph has tests of it and no
  bound for it."
  [graphs modules]
  (let [has-bound (set (mapcat #(keys (:bounds %)) graphs))
        tested-unbounded (set (for [gr graphs
                                    id (edges/test-ids gr)
                                    m (get modules id)
                                    :when (not (contains? (:bounds gr) m))]
                                m))]
    (into {}
          (for [m has-bound
                :when (not (contains? tested-unbounded m))]
            [m (conj (into #{} (mapcat #(get (:bounds %) m)) graphs) m)]))))

(defn- id-bound-fn
  "The effective bound that applies to an id, or nil."
  [effective modules id]
  (when-let [ms (get modules id)]
    (let [bs (map #(get effective %) ms)]
      (when (every? some? bs)
        (into #{} (mapcat identity bs))))))

(defn- inside-fn [modules bound]
  (fn [id]
    (let [ms (get modules id)]
      (or (nil? ms) (boolean (some #(contains? bound %) ms))))))

(defn- cut-graph
  "The graph with every subject outside `bound` cut out, and no bounds."
  [gr bound modules]
  (let [inside? (inside-fn modules bound)]
    (edges/graph
     {:lang (:lang gr)
      :subjects (filterv #(inside? (:id %)) (:subjects gr))
      :tests (filterv inside? (edges/test-ids gr))
      :edges (filterv (fn [e]
                        (and (or (= "*" (:from e)) (inside? (:from e)))
                             (or (= "*" (:to e)) (inside? (:to e)))))
                      (:edges gr))
      :affects-all? (:affects-all? gr)
      :unresolved (:unresolved gr)})))

(defspec bounded-selection-is-a-subset-of-unbounded
  300
  (prop/for-all [{:keys [graphs]} gen-scenario
                 change gen-change]
    (let [tests (scenario-tests graphs)]
      (set/subset? (selected graphs change tests)
                   (selected (mapv #(dissoc % :bounds) graphs) change tests)))))

(defspec bound-listing-every-module-changes-nothing
  300
  (prop/for-all [{:keys [graphs]} gen-scenario
                 change gen-change]
    (let [all-mods (vec (distinct (keep :module (mapcat :subjects graphs))))
          full-bound (into {} (for [m all-mods] [m all-mods]))
          gr-full (mapv #(assoc (dissoc % :bounds) :bounds full-bound) graphs)
          tests (scenario-tests graphs)]
      (= (selected gr-full change tests)
         (selected (mapv #(dissoc % :bounds) graphs) change tests)))))

(defspec affects-all-is-decided-before-bounds
  300
  (prop/for-all [{:keys [graphs]} gen-scenario
                 change gen-change]
    (let [tests (scenario-tests graphs)
          ans (graph/select graphs change tests)]
      (or (not (get-in ans [:witness :affects-all?]))
          (= (get-in ans [:value :selected]) (set tests))))))

(defspec bounded-answer-equals-unbounded-on-cut-graph
  300
  (prop/for-all [{:keys [graphs]} gen-scenario
                 change gen-change]
    (let [modules (module-of-graphs graphs)
          effective (effective-bounds graphs modules)
          tests (scenario-tests graphs)
          ans (graph/select graphs change tests)]
      (if (get-in ans [:witness :affects-all?])
        true
        (let [bounded-all (get-in ans [:value :selected])
              by-bound (reduce (fn [m t]
                                 (if-let [b (id-bound-fn effective modules t)]
                                   (update m b (fnil conj []) t)
                                   m))
                               {}
                               tests)]
          (every? (fn [[bound ts]]
                    (let [cuts (mapv #(cut-graph % bound modules) graphs)]
                      (= (set (filter bounded-all ts))
                         (selected cuts change ts))))
                  by-bound))))))

(def ^:private gen-any-delta
  "A delta of every form: body, interface, both, equal texts, no text."
  (gen/fmap (fn [[id texts]] (assoc texts :id id))
            (gen/tuple id-set
                       (gen/elements [{:old-body "a" :new-body "b"}
                                      {:old-interface "a" :new-interface "b"}
                                      {:old-body "a" :new-body "b"
                                       :old-interface "a" :new-interface "b"}
                                      {:old-body "a" :new-body "b"
                                       :old-interface "a" :new-interface "a"}
                                      {:old-body "a" :new-body "a"}
                                      {}]))))

(def ^:private gen-any-change
  (gen/fmap (fn [[ds aa?]]
              (cond-> {:rev 1 :deltas ds}
                aa? (assoc :affects-all? true)))
            (gen/tuple (gen/vector gen-any-delta 0 3)
                       (gen/frequency [[19 (gen/return false)] [1 (gen/return true)]]))))

(def ^:private gen-walked-scenario
  "gen-scenario, three times in four without its affects-all triggers: with
  them most changes select everything and no walk is compared."
  (gen/fmap (fn [[scenario keep?]]
              (if keep?
                scenario
                (update scenario :graphs
                        (partial mapv (fn [gr]
                                        (update gr :edges
                                                (partial filterv #(not= :affects-all (:kind %)))))))))
            (gen/tuple gen-scenario
                       (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]]))))

(defn- reference-selected
  "What the old walk selects: a test with a bound is asked on the graphs cut
  to that bound, any other test on the whole graphs."
  [graphs change tests]
  (let [modules (module-of-graphs graphs)
        effective (effective-bounds graphs modules)
        whole (impact-walk/reference-impact graphs change)]
    (if (:affects-all? whole)
      (set tests)
      (set (filter (fn [t]
                     (contains?
                      (:ids (if-let [bound (id-bound-fn effective modules t)]
                              (impact-walk/reference-impact
                               (mapv #(cut-graph % bound modules) graphs) change)
                              whole))
                      t))
                   tests)))))

(defspec impact-and-select-equal-the-old-walk
  2000
  (prop/for-all [{:keys [graphs]} gen-walked-scenario
                 change gen-any-change]
    (let [tests (scenario-tests graphs)]
      (and (= (impact-walk/reference-impact graphs change)
              (graph/impact graphs change))
           (= (reference-selected graphs change tests)
              (selected graphs change tests))))))

(defspec why-agrees-with-select
  300
  (prop/for-all [{:keys [graphs]} gen-scenario
                 change gen-change]
    (let [tests (scenario-tests graphs)
          ans (graph/select graphs change tests)]
      (if (get-in ans [:witness :affects-all?])
        true
        (let [sel (get-in ans [:value :selected])]
          (every? (fn [t]
                    (= (contains? sel t)
                       (some? (graph/why graphs change t))))
                  tests))))))

(def ^:private perf-subjects 13000)
(def ^:private perf-edges 70000)
(def ^:private perf-tests 3000)
(def ^:private perf-bounded 50)

(defn- perf-graph
  "A generated graph of 13,000 subjects, 70,000 edges, 3,000 tests and 50
  bounded modules. Each test depends on a definition of its own module, and
  the bounds of every module list itself and four neighbours."
  []
  (let [mods (mapv #(str "m" %) (range perf-bounded))
        n-mods (count mods)
        mod-of-index (fn [i] (mods (mod i n-mods)))
        mk (fn [id kind module]
             (subject/make {:id id :kind kind :lang "x" :module module
                            :interface id :body id}))
        defs (vec (for [i (range (- perf-subjects perf-tests))]
                    (mk (str "s" i) :definition (mod-of-index i))))
        tests (vec (for [i (range perf-tests)]
                     (mk (str "t" i "-test") :test (mod-of-index i))))
        subjects (vec (concat defs tests))
        ids (mapv :id subjects)
        def-ids (mapv :id defs)
        n (count ids)
        def-n (count def-ids)
        test-edges (vec (for [i (range perf-tests)]
                          (edges/edge (str "t" i "-test")
                                      (def-ids (mod i def-n))
                                      :uses :body)))
        gen-edges (vec (for [i (range perf-edges)
                             :let [a (ids (mod i n))
                                   b (ids (mod (+ (* i 7) (quot i n) 5033) n))]]
                         (edges/edge a b :uses :body)))
        es (vec (take perf-edges (distinct (concat test-edges gen-edges))))
        es (if (= perf-edges (count es))
             es
             (vec (concat es
                          (take (- perf-edges (count es))
                                (distinct (for [i (range (* 2 perf-edges))
                                                :let [a (ids (mod (+ i 3) n))
                                                      b (ids (mod (+ (* i 11) (quot i n) 3187) n))]]
                                            (edges/edge a b :requires :body)))))))
        bounds (into {}
                     (for [m (range n-mods)]
                       [(mods m)
                        (vec (distinct
                              (concat [(mods m)]
                                      (for [k (range 1 5)]
                                        (mods (mod (+ (* 7 m) k 13) n-mods))))))]))]
    (edges/graph {:lang "x"
                  :subjects subjects
                  :tests (mapv :id tests)
                  :edges es
                  :bounds bounds})))

(deftest select-is-fast-on-a-large-bounded-graph
  (let [gr (perf-graph)
        subjects (count (:subjects gr))
        es (count (:edges gr))
        bounded (count (:bounds gr))
        test-count (count (edges/test-ids gr))
        _ (is (= subjects perf-subjects))
        _ (is (= es perf-edges))
        _ (is (= bounded perf-bounded))
        _ (is (= test-count perf-tests))
        change {:rev 1 :deltas [{:id "s0" :old-body "a" :new-body "b"}]}
        start (System/nanoTime)
        ans (graph/select gr change (edges/test-ids gr))
        elapsed-ms (/ (- (System/nanoTime) start) 1e6)]
    (is (seq (get-in ans [:value :selected])) "the generated graph selects some tests")
    (is (< elapsed-ms 2000)
        (str "select took " elapsed-ms " ms on " subjects " subjects, "
             es " edges, " test-count " tests, " bounded " bounded modules"))
    (println "select elapsed-ms:" elapsed-ms)))

(deftest why-is-fast-for-a-thousand-selected-tests
  (let [gr (perf-graph)
        tests (edges/test-ids gr)
        ;; each test t<i>-test depends on definition s<i>, so 1000 moved
        ;; definitions select about 1000 tests, each reached over an edge
        change {:rev 1
                :deltas (mapv (fn [i] {:id (str "s" i) :old-body "a" :new-body "b"})
                              (range 1000))}
        sel (get-in (graph/select gr change tests) [:value :selected])
        picked (take 1000 (sort sel))
        _ (is (>= (count sel) 1000) "the change selects at least 1000 tests")
        start (System/nanoTime)
        explain (graph/explainer gr change)
        paths (doall (map explain picked))
        elapsed-ms (/ (- (System/nanoTime) start) 1e6)]
    (is (= 1000 (count paths)))
    (is (every? #(and (some? %) (> (count %) 1)) paths)
        "every selected test has a path through an edge, not itself")
    (is (< elapsed-ms 10000)
        (str "explaining 1000 selected tests took " elapsed-ms " ms"))
    (println "why elapsed-ms:" elapsed-ms)))
