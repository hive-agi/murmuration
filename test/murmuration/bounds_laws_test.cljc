(ns murmuration.bounds-laws-test
  "Laws of bounded selection as properties on small random graphs."
  (:require [clojure.set :as set]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]
            [clojure.test :refer [deftest is testing]]))

(def ^:private gen-id
  (gen/elements ["a" "b" "c" "d" "t1-test" "t2-test"]))
(def ^:private gen-module (gen/elements ["m1" "m2" "m3" nil]))
(def ^:private gen-kind (gen/elements [:uses :requires :names-at-run-time :reads-resource]))
(def ^:private gen-on (gen/elements [:body :interface]))
(def ^:private gen-edge-spec
  (gen/one-of
   [(gen/tuple gen-id gen-id gen-kind gen-on)
    (gen/tuple gen-id (gen/return "*") (gen/return :names-at-run-time) gen-on)
    (gen/tuple (gen/return "*") gen-id (gen/return :affects-all) gen-on)]))

(deftest why-follows-the-bound
  (let [mk (fn [id kind module] (subject/make {:id id :kind kind :lang "x" :module module :interface id :body id}))
        gr (edges/graph
            {:lang "x"
             :subjects [(mk "app" :definition "m3")
                        (mk "lib" :definition "m1")
                        (mk "t1-test" :test "t1")]
             :tests ["t1-test"]
             :edges [(edges/edge "t1-test" "app" :uses :body)
                     (edges/edge "app" "lib" :uses :body)]
             :bounds {"t1" ["t1" "m1"]}})
        change {:rev 1 :deltas [{:id "lib" :old-body "a" :new-body "b"}]}]
    (testing "unbounded why explains by the shortest path"
      (is (= ["t1-test" "app" "lib"]
             (graph/why (dissoc gr :bounds) change "t1-test"))))
    (testing "bounded why does not explain by a path outside the bound"
      (is (nil? (graph/why gr change "t1-test"))))
    (testing "bounded why still explains a path inside the bound"
      (let [gr2 (edges/graph
                 {:lang "x"
                  :subjects (concat (:subjects gr)
                                    [(mk "mid" :definition "m2")])
                  :tests ["t1-test"]
                  :edges (conj (vec (:edges gr))
                               (edges/edge "t1-test" "mid" :uses :body)
                               (edges/edge "mid" "lib" :uses :body))
                  :bounds {"t1" ["t1" "m2" "m1"]}})]
        (is (= ["t1-test" "mid" "lib"] (graph/why gr2 change "t1-test")))))
    (testing "a test whose own module is outside its bound has no why"
      (is (nil? (graph/why gr change "other-test"))))))

(def ^:private fixed-ids ["a" "b" "c" "d" "t1-test" "t2-test"])

(def ^:private fixed-ids ["a" "b" "c" "d" "t1-test" "t2-test"])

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

(def gen-bounded-graph
  (gen/fmap
   (fn [[mods edge-specs bounds-entries]]
     (let [module-of (zipmap fixed-ids mods)
           bounds (into {}
                        (for [[k ms] bounds-entries
                              :when (not= k nil)]
                          [k (vec (distinct (remove nil? ms)))]))]
       (build-graph module-of edge-specs bounds)))
   (gen/tuple
    (gen/vector gen-module (count fixed-ids))
    (gen/vector gen-edge-spec 0 10)
    (gen/vector (gen/tuple (gen/elements ["m1" "m2" "m3" "t1" "t2"])
                           (gen/vector (gen/elements ["m1" "m2" "m3" "t1" "t2"]) 0 3))
                0 4))))

(def ^:private gen-change
  (gen/fmap (fn [[ids aa?]]
              (cond-> {:rev 1 :deltas (mapv (fn [id] {:id id :old-body "a" :new-body "b"}) ids)}
                aa? (assoc :affects-all? true)))
            (gen/tuple (gen/vector gen-id 1 3) gen/boolean)))

(defn- selected [gr change test-ids]
  (get-in (graph/select gr change test-ids) [:value :selected]))

(defn- module-of-graph
  "id -> module for subjects that carry a module."
  [gr]
  (into {} (for [s (:subjects gr) :when (some? (:module s))]
             [(:id s) (:module s)])))

(defn- inside-fn
  "Predicate for a bound (a set of modules): a subject without :module and
  an unknown id are always inside."
  [modules bound]
  (fn [id]
    (let [m (get modules id)]
      (or (nil? m) (contains? bound m)))))

(defn- cut-graph
  "The graph with every subject outside `bound` cut out, and no bounds."
  [gr bound modules]
  (let [bound (set bound)
        inside? (inside-fn modules bound)]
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
  40
  (prop/for-all [gr gen-bounded-graph
                 change gen-change]
    (let [tests (edges/test-ids gr)]
      (set/subset? (selected gr change tests)
                   (selected (dissoc gr :bounds) change tests)))))

(defspec bound-listing-every-module-changes-nothing
  40
  (prop/for-all [gr gen-bounded-graph
                 change gen-change]
    (let [all-mods (vec (distinct (keep :module (:subjects gr))))
          full-bound (into {} (for [m all-mods] [m all-mods]))
          gr-full (assoc (dissoc gr :bounds) :bounds full-bound)
          tests (edges/test-ids gr)]
      (= (selected gr-full change tests)
         (selected (dissoc gr :bounds) change tests)))))

(defspec affects-all-is-decided-before-bounds
  30
  (prop/for-all [gr gen-bounded-graph
                 change gen-change]
    (let [tests (edges/test-ids gr)
          ans (graph/select gr change tests)]
      (or (not (get-in ans [:witness :affects-all?]))
          (= (get-in ans [:value :selected]) (set tests))))))

(defspec bounded-answer-equals-unbounded-on-cut-graph
  30
  (prop/for-all [gr gen-bounded-graph
                 change gen-change]
    (let [modules (module-of-graph gr)
          tests (edges/test-ids gr)
          ans (graph/select gr change tests)]
      (if (get-in ans [:witness :affects-all?])
        true
        (let [bounded-all (get-in ans [:value :selected])]
          (every? (fn [[m bound]]
                    ;; A bound that does not include the test's own module cuts
                    ;; the test itself out; the law is about a real program.
                    (if-not (contains? (set bound) m)
                      true
                      (let [cut (cut-graph gr bound modules)
                            mod-tests (filterv #(= m (get modules %)) tests)]
                        (= (set (filter bounded-all mod-tests))
                           (selected cut change mod-tests)))))
                  (:bounds gr)))))))
