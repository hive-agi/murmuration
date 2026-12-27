(ns murmuration.graph-test
  "Core tests on made-up graphs: no Clojure concept anywhere."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(defn- s [id kind]
  (subject/make {:id id :kind kind :lang "x" :interface id :body id}))

(defn- edge-map
  "A ready edge map, or [from to kind on?] built into one."
  [e]
  (if (map? e)
    e
    (let [[from to kind on] e]
      (if on (edges/edge from to kind on) (edges/edge from to kind)))))

(defn- g
  "Build a graph from ids and edge maps or [from to kind on?] vectors. The
  result must validate: a malformed edge fails the test that built it."
  [ids edge-specs]
  (let [gr (edges/graph {:lang "x"
                         :subjects (mapv #(s % (if (.contains ^String % "-test") :test :definition))
                                         ids)
                         :tests (filterv #(.contains ^String % "-test") ids)
                         :edges (mapv edge-map edge-specs)})]
    (is (edges/valid-graph? gr) (str "test graph invalid: " (pr-str gr)))
    gr))

(defn- d-body [id] {:id id :old-body "a" :new-body "b"})
(defn- d-iface [id] {:id id :old-interface "a" :new-interface "b"})
(defn- d-same-body [id] {:id id :old-body "a" :new-body "a"})

(deftest body-change-reaches-body-edge-only
  (let [gr (g ["app" "lib" "app-test" "contract-test"]
              [["app" "lib" :uses :body]
               ["app-test" "app" :uses :body]
               ["contract-test" "lib" :uses :interface]])]
    (testing "a body move reaches :on :body dependents transitively"
      (let [imp (graph/impact gr {:rev 1 :deltas [(d-body "lib")]})]
        (is (contains? (:ids imp) "app"))
        (is (contains? (:ids imp) "app-test"))
        (is (not (contains? (:ids imp) "contract-test")))))
    (testing "an interface move reaches :on :interface dependents too"
      (let [imp (graph/impact gr {:rev 1 :deltas [(d-iface "lib")]})]
        (is (contains? (:ids imp) "contract-test"))))
    (testing "an interface move keeps its kind through a :on :body edge"
      (let [gr2 (g ["app" "lib" "contract-test"]
                   [["app" "lib" :uses :body]
                    ["contract-test" "app" :uses :interface]])]
        (is (contains? (:ids (graph/impact gr2 {:rev 1 :deltas [(d-iface "lib")]}))
                       "contract-test"))))
    (testing "an unchanged delta moves nothing"
      (is (empty? (:ids (graph/impact gr {:rev 1 :deltas [(d-same-body "lib")]})))))))

(deftest selection
  (let [gr (g ["app" "lib" "app-test" "other-test"]
              [["app" "lib" :uses :body]
               ["app-test" "app" :uses :body]])
        ans (graph/select gr {:rev 1 :deltas [(d-body "lib")]}
                          ["app-test" "other-test"])]
    (is (= :assumed (:strength ans)))
    (is (= #{"app-test"} (get-in ans [:value :selected])))
    (is (= #{"other-test"} (get-in ans [:value :skipped])))
    (is (= #{} (get-in ans [:value :unresolved])))
    (is (false? (get-in ans [:witness :affects-all?])))))

(deftest union-of-old-and-new-edges
  (testing "an edge deleted in the new revision is still read from the old one"
    (let [old (g ["app" "lib" "app-test"] [["app-test" "app" :uses :body]
                                           ["app" "lib" :uses :body]])
          new (g ["app" "lib" "app-test"] [["app-test" "app" :uses :body]])]
      (is (= #{"app-test"}
             (get-in (graph/select [old new] {:rev 2 :deltas [(d-body "lib")]}
                                   ["app-test"])
                     [:value :selected])))))
  (testing "a deleted test subject is still known from the old graph"
    (let [old (g ["app" "lib" "gone-test"] [["gone-test" "lib" :uses :body]])
          new (g ["app" "lib"] [])]
      (is (= #{"gone-test"}
             (get-in (graph/select [old new] {:rev 2 :deltas [(d-body "lib")]}
                                   ["gone-test"])
                     [:value :selected]))))))

(deftest unresolved-lookup-is-not-select-all
  (testing "V with an unresolved lookup is moved by every change that moves anything, with its dependents, nothing more"
    (let [gr (g ["a" "b" "c-test" "d-test"]
                [["a" "b" :uses :body]
                 ["c-test" "a" :uses :body]
                 ["d-test" "c-test" :uses :body]
                 (edges/unresolved-edge "a")])
          imp (graph/impact gr {:rev 1 :deltas [(d-body "b")]})]
      (is (false? (:affects-all? imp)))
      (is (contains? (:ids imp) "a"))
      (is (contains? (:ids imp) "c-test"))
      (is (contains? (:ids imp) "d-test"))
      (is (= :assumed
             (:strength (graph/select gr {:rev 1 :deltas [(d-body "b")]}
                                      ["c-test" "d-test"]))))))
  (testing "an unrelated change x selects a and c-test and skips free-test"
    (let [gr2 (g ["a" "c-test" "free-test" "x"]
                 [["c-test" "a" :uses :body]
                  (edges/unresolved-edge "a")])
          ans (graph/select gr2 {:rev 1 :deltas [(d-body "x")]}
                             ["c-test" "free-test"])]
      (is (false? (get-in ans [:witness :affects-all?])))
      (is (= #{"c-test"} (get-in ans [:value :selected])))
      (is (= #{"free-test"} (get-in ans [:value :skipped])))))
  (testing "only free-test moved selects free-test, a is always moved, c-test follows a"
    (let [gr3 (g ["a" "c-test" "free-test"]
                 [["c-test" "a" :uses :body]
                  (edges/unresolved-edge "a")])
          ans (graph/select gr3 {:rev 1 :deltas [(d-body "free-test")]}
                             ["c-test" "free-test"])]
      (is (= #{"c-test" "free-test"} (get-in ans [:value :selected]))))))

(deftest empty-change-moves-nothing
  (let [gr (g ["a" "c-test" "free-test"]
              [["c-test" "a" :uses :body]
               ["free-test" "a" :uses :body]
               (edges/unresolved-edge "a")
               ["*" "a" :affects-all]])]
    (testing "no deltas"
      (is (= #{} (:ids (graph/impact gr {:rev 1 :deltas []}))))
      (is (= #{"c-test" "free-test"}
             (get-in (graph/select gr {:rev 1 :deltas []} ["c-test" "free-test"])
                     [:value :skipped]))))
    (testing "deltas whose old and new text are equal"
      (is (= #{} (:ids (graph/impact gr {:rev 1 :deltas [(d-same-body "a")
                                                          {:id "c-test" :old-interface "x" :new-interface "x"}]})))))
    (testing "but a change marked affects-all? still selects all"
      (is (= #{"c-test" "free-test"}
             (get-in (graph/select gr {:rev 1 :deltas [] :affects-all? true}
                                   ["c-test" "free-test"]) [:value :selected]))))))

(deftest whole-domain-unresolved-selects-all
  (let [gr (g ["app" "lib" "app-test" "other-test"]
              [["app" "lib" :uses :body]
               ["app-test" "app" :uses :body]])]
    (testing "change marked affects-all"
      (is (= #{"app-test" "other-test"}
             (get-in (graph/select gr {:rev 1 :deltas [] :affects-all? true}
                                   ["app-test" "other-test"])
                     [:value :selected]))))
    (testing "graph marked affects-all (unanalysed file or configuration)"
      (is (= #{"app-test" "other-test"}
             (get-in (graph/select (assoc gr :affects-all? true)
                                   {:rev 1 :deltas [(d-body "lib")]}
                                   ["app-test" "other-test"])
                     [:value :selected]))))
    (testing "an affects-all star -> V edge selects all when V moves"
      (let [g2 (g ["app" "lib" "app-test" "other-test"]
                  [["app" "lib" :uses :body]
                   ["app-test" "app" :uses :body]
                   ["*" "lib" :affects-all]])]
        (is (= #{"app-test" "other-test"}
               (get-in (graph/select g2 {:rev 1 :deltas [(d-body "lib")]}
                                     ["app-test" "other-test"])
                       [:value :selected])))
        (is (= #{"other-test"}
               (get-in (graph/select g2 {:rev 1 :deltas [(d-body "app")]}
                                     ["app-test" "other-test"]) [:value :skipped])))))))

(deftest containment
  (let [gr (g ["mid" "leaf" "mid-test" "leaf-test" "alone-test"]
              [["mid" "leaf" :uses :body]
               ["mid-test" "mid" :uses :body]
               ["leaf-test" "leaf" :uses :body]])]
    (is (= #{"leaf" "mid" "mid-test" "leaf-test"}
           (:ids (graph/impact gr {:rev 1 :deltas [(d-body "leaf")]}))))
    (is (= #{"alone-test"}
           (get-in (graph/select gr {:rev 1 :deltas [(d-body "leaf")]}
                                 ["mid-test" "leaf-test" "alone-test"])
                   [:value :skipped])))))

(defn- s-mod
  "A subject carrying :module (nil means no module)."
  [id kind module]
  (subject/make {:id id :kind kind :lang "x" :module module
                 :interface id :body id}))

(defn- gb
  "Build a graph from [id module] subjects and edge specs, with optional
  :bounds. Ids ending in -test are test subjects."
  ([subjects edge-specs] (gb subjects edge-specs nil))
  ([subjects edge-specs bounds]
   (let [gr (edges/graph
             {:lang "x"
              :subjects (mapv (fn [[id m]]
                                (s-mod id (if (.endsWith ^String id "-test") :test :definition) m))
                              subjects)
              :tests (vec (keep (fn [[id _]] (when (.endsWith ^String id "-test") id)) subjects))
              :edges (mapv edge-map edge-specs)
              :bounds bounds})]
     (is (edges/valid-graph? gr) (str "test graph invalid: " (pr-str gr)))
     gr)))

(defn- selected [gr change test-ids]
  (get-in (graph/select gr change test-ids) [:value :selected]))

(deftest bounds-keep-a-test-walk-inside-its-bound
  (let [gr (gb [["app" "m3"] ["mid" "m2"] ["lib" "m1"] ["shared" nil]
                ["t1-test" "t1"] ["t2-test" "t2"]]
               [["t1-test" "app" :uses :body]
                ["app" "mid" :uses :body]
                ["mid" "lib" :uses :body]
                ["t2-test" "shared" :uses :body]]
               {"t1" ["t1" "m1"] "t2" ["t2" "m3"]})]
    (testing "an unbounded walk selects t1-test for a move of lib"
      (is (= #{"t1-test"}
             (selected (dissoc gr :bounds) {:rev 1 :deltas [(d-body "lib")]}
                       ["t1-test" "t2-test"]))))
    (testing "a bounded walk stays inside the bound: m3 and m2 are not steps for t1"
      (is (= #{}
             (selected gr {:rev 1 :deltas [(d-body "lib")]}
                       ["t1-test" "t2-test"]))))
    (testing "a move inside the bound still reaches the test"
      (let [gr2 (gb [["app" "m3"] ["lib" "m1"] ["t1-test" "t1"]]
                    [["t1-test" "app" :uses :body]
                     ["app" "lib" :uses :body]]
                    {"t1" ["t1" "m1" "m3"]})]
        (is (= #{"t1-test"}
               (selected gr2 {:rev 1 :deltas [(d-body "lib")]} ["t1-test"])))))
    (testing "a module is always inside its own bound, also when the vector does not list it"
      (let [gr-narrow (gb [["app" "m3"] ["lib" "m1"] ["t1-test" "t1"]]
                          [["t1-test" "app" :uses :body]
                           ["app" "lib" :uses :body]]
                          {"t1" ["m1" "m3"]})]
        (is (= #{"t1-test"} (selected gr-narrow {:rev 1 :deltas [(d-body "lib")]} ["t1-test"])))))
    (testing "a delta on a module outside the bound does not move the test"
      (let [gr3 (gb [["app" "m3"] ["lib" "m1"] ["t1-test" "t1"]]
                    [["t1-test" "app" :uses :body]
                     ["app" "lib" :uses :body]]
                    {"t1" ["t1" "m1"]})]
        (is (= #{} (selected gr3 {:rev 1 :deltas [(d-body "app")]} ["t1-test"])))))
    (testing "a subject without :module, and an id no graph describes, are always inside"
      (let [gr4 (gb [["shared" nil] ["t1-test" "t1"]]
                    [["t1-test" "shared" :uses :body]]
                    {"t1" ["t1"]})]
        (is (= #{"t1-test"} (selected gr4 {:rev 1 :deltas [(d-body "shared")]} ["t1-test"])))))
    (testing "a module that is not a key of :bounds has no bound"
      (let [gr5 (gb [["app" "m3"] ["lib" "m1"] ["t9-test" "t9"]]
                    [["t9-test" "app" :uses :body]
                     ["app" "lib" :uses :body]]
                    {"t1" ["m1"]})]
        (is (= #{"t9-test"} (selected gr5 {:rev 1 :deltas [(d-body "lib")]} ["t9-test"])))))))

(deftest bounds-decide-after-affects-all
  (let [gr (gb [["app" "m3"] ["lib" "m1"] ["t1-test" "t1"]]
               [["t1-test" "app" :uses :body]
                ["app" "lib" :uses :body]
                ["*" "lib" :affects-all]]
               {"t1" ["t1" "m1"]})]
    (testing "a trigger still selects all"
      (is (= #{"t1-test"}
             (selected gr {:rev 1 :deltas [(d-body "lib")]} ["t1-test"]))))
    (testing "an affects-all change still selects all"
      (is (= #{"t1-test"}
             (selected gr {:rev 1 :deltas [] :affects-all? true} ["t1-test"]))))))

(deftest bounds-with-several-graphs-and-unions
  (testing "the bound of a module is the union of its bounds in the graphs that bound it"
    (let [old (gb [["app" "m1"] ["lib" "m2"] ["t1-test" "t1"]]
                  [["t1-test" "app" :uses :body]
                   ["app" "lib" :uses :body]]
                  {"t1" ["t1" "m1"]})
          new (gb [["app" "m1"] ["lib" "m2"] ["t1-test" "t1"]]
                  [["t1-test" "app" :uses :body]
                   ["app" "lib" :uses :body]]
                  {"t1" ["t1" "m1" "m2"]})]
      (is (= #{"t1-test"}
             (get-in (graph/select [old new] {:rev 2 :deltas [(d-body "lib")]} ["t1-test"])
                     [:value :selected])))))
  (testing "an uncertain lookup outside the bound does not move the test"
    (let [gr (gb [["a" "m1"] ["t1-test" "t1"]]
                 [["t1-test" "a" :uses :body]
                  (edges/unresolved-edge "a")]
                 {"t1" ["t1"]})]
      (is (= #{} (selected gr {:rev 1 :deltas [(d-body "a")]} ["t1-test"])))))
  (testing "a graph with tests of the module but no bound means no bound"
    (let [old (gb [["app" "m1"] ["t1-test" "t1"]]
                  [["t1-test" "app" :uses :body]]
                  {"t1" ["t1" "m1"]})
          new (gb [["app" "m1"] ["t1-test" "t1"]]
                  [["t1-test" "app" :uses :body]])]
      (is (= #{"t1-test"}
             (get-in (graph/select [old new] {:rev 2 :deltas [(d-body "app")]} ["t1-test"])
                     [:value :selected]))))))

(def gen-id (gen/elements ["a" "b" "c" "d" "e" "t1-test" "t2-test"]))
(def gen-kind (gen/elements [:uses :requires :names-at-run-time :reads-resource]))
(def gen-on (gen/elements [:body :interface]))
(def gen-edge
  "Ordinary edges, an unresolved lookup V -> star, and an affects-all trigger
  star -> V."
  (gen/one-of
   [(gen/tuple gen-id gen-id gen-kind gen-on)
    (gen/tuple gen-id (gen/return "*") (gen/return :names-at-run-time) gen-on)
    (gen/tuple (gen/return "*") gen-id (gen/return :affects-all) gen-on)]))
(def gen-graph
  (gen/fmap (fn [[ids es]]
              (let [ids (vec (distinct (concat ["a" "b" "t1-test" "t2-test"] ids)))
                    es (filter (fn [[f t _ _]] (not= f t)) (vec (distinct es)))]
                (g ids es)))
            (gen/tuple (gen/vector gen-id 0 4) (gen/vector gen-edge 0 10))))
(def gen-changed (gen/vector gen-id 1 3))

(defn- reference-impact
  "The old impact walk, kept here as the reference the frontier walk must equal."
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
                          (let [has-i (or (contains? d :old-interface) (contains? d :new-interface))
                                has-b (or (contains? d :old-body) (contains? d :new-body))
                                interface? (if-not (or has-i has-b)
                                             true
                                             (and has-i (not= (:old-interface d) (:new-interface d))))
                                body? (if-not (or has-i has-b)
                                        true
                                        (and has-b (not= (:old-body d) (:new-body d))))]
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

(def gen-delta
  (gen/one-of [(gen/fmap d-body gen-id) (gen/fmap d-iface gen-id)]))

(def gen-change
  (gen/fmap (fn [[ds aa?]]
              (cond-> {:rev 1 :deltas ds}
                aa? (assoc :affects-all? true)))
            (gen/tuple (gen/vector gen-delta 0 4) gen/boolean)))

(defspec frontier-walk-equals-reference-walk
  40
  (prop/for-all [gr gen-graph
                 change gen-change]
    (= (reference-impact gr change) (graph/impact gr change))))

(defspec selection-is-a-partition
  50
  (prop/for-all [gr gen-graph
                 ids gen-changed]
    (let [test-ids (edges/test-ids gr)
          ans (graph/select gr {:rev 1 :deltas (map d-body ids)} test-ids)
          sel (get-in ans [:value :selected])
          sk (get-in ans [:value :skipped])]
      (and (= sel (set (filter sel test-ids)))
           (= sk (set (filter sk test-ids)))
           (empty? (set/intersection sel sk))
           (= (set test-ids) (set/union sel sk))
           (= :assumed (:strength ans))))))

(defspec impact-closed-under-body-edges
  50
  (prop/for-all [gr gen-graph
                 ids gen-changed]
    (let [imp (graph/impact gr {:rev 1 :deltas (map d-body ids)})]
      (or (:affects-all? imp)
          (every? (fn [e]
                    (let [t (:to e) f (:from e)]
                      (cond
                        (= "*" f) true
                        (= "*" t) (contains? (:ids imp) f)
                        :else (or (not (contains? (:ids imp) t))
                                  (contains? (:ids imp) f)))))
                  (filter #(= :body (:on %)) (:edges gr)))))))

(defspec interface-change-reaches-every-direct-dependent
  50
  (prop/for-all [gr gen-graph
                 id gen-id]
    (let [imp (graph/impact gr {:rev 1 :deltas [(d-iface id)]})]
      (or (:affects-all? imp)
          (every? (fn [e]
                    (or (not= id (:to e))
                        (contains? (:ids imp) (:from e))))
                  (:edges gr))))))

(defspec property-empty-change-moves-nothing
  30
  (prop/for-all [gr gen-graph
                 ids gen-changed]
    (and (empty? (:ids (graph/impact gr {:rev 1 :deltas []})))
         (let [eq-deltas (for [id ids]
                           {:id id
                            :old-body (str "same-" id) :new-body (str "same-" id)
                            :old-interface (str "same-i-" id) :new-interface (str "same-i-" id)})]
           (empty? (:ids (graph/impact gr {:rev 1 :deltas eq-deltas})))))))

(defspec a-trigger-move-selects-all
  30
  (prop/for-all [gr gen-graph
                 v gen-id]
    (let [trigger-graph
          (edges/graph
           {:lang "x"
            :subjects (:subjects gr)
            :tests (:tests gr)
            :edges (conj (mapv edge-map
                               (filter (fn [e]
                                         (not (and (= :affects-all (:kind e))
                                                   (= v (:to e)))))
                                       (map edge-map (:edges gr))))
                         (edges/affects-all-edge v))})
          imp (graph/impact trigger-graph {:rev 1 :deltas [(d-body v)]})]
      (or (:affects-all? imp)
          (= (set (map :id (:subjects trigger-graph))) (:ids imp))))))

(deftest why-agrees-with-select
  (testing "an :on :interface edge carries only an interface move"
    (let [gr (g ["lib" "contract-test"]
                [["contract-test" "lib" :uses :interface]])
          body-change {:rev 1 :deltas [(d-body "lib")]}
          iface-change {:rev 1 :deltas [(d-iface "lib")]}]
      (is (= #{} (selected gr body-change ["contract-test"])))
      (is (nil? (graph/why gr body-change "contract-test")))
      (is (= #{"contract-test"} (selected gr iface-change ["contract-test"])))
      (is (= ["contract-test" "lib"] (graph/why gr iface-change "contract-test")))))
  (testing "a delta with equal old and new text is no goal"
    (let [gr (g ["lib" "app-test"]
                [["app-test" "lib" :uses :body]])]
      (is (= #{} (selected gr {:rev 1 :deltas [(d-same-body "lib")]} ["app-test"])))
      (is (nil? (graph/why gr {:rev 1 :deltas [(d-same-body "lib")]} "app-test")))))
  (testing "a change that moves nothing has no why, not even a path to *"
    (let [gr (g ["a" "a-test"]
                [["a-test" "a" :uses :body]
                 (edges/unresolved-edge "a")])]
      (is (= #{} (selected gr {:rev 1 :deltas []} ["a-test"])))
      (is (nil? (graph/why gr {:rev 1 :deltas []} "a-test")))))
  (testing "when everything is selected why is nil"
    (let [gr (g ["lib" "app-test" "other-test"]
                [["app-test" "lib" :uses :body]
                 ["*" "lib" :affects-all]])
          change {:rev 1 :deltas [(d-body "lib")]}]
      (is (= #{"app-test" "other-test"} (selected gr change ["app-test" "other-test"])))
      (is (nil? (graph/why gr change "app-test")))
      (is (nil? (graph/why gr change "other-test")))))
  (testing "a delta with an interface change reaches an :on :interface dependent"
    (let [gr (g ["lib" "app" "contract-test"]
                [["app" "lib" :uses :interface]
                 ["contract-test" "app" :uses :body]])]
      (is (= ["contract-test" "app" "lib"]
             (graph/why gr {:rev 1 :deltas [(d-iface "lib")]} "contract-test"))))))
