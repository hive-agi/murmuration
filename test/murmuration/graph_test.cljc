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
