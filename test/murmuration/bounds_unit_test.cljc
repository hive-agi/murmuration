(ns murmuration.bounds-unit-test
  "Unit cases of bounded selection: uncertain lookups, modules across graphs,
  and a module always inside its own bound."
  (:require [clojure.test :refer [deftest is testing]]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(defn- mk [id kind module]
  (subject/make {:id id :kind kind :lang "x" :module module
                 :interface id :body id}))

(defn- selected [g change test-ids]
  (get-in (graph/select g change test-ids) [:value :selected]))

(defn- d-body [id] {:id id :old-body "a" :new-body "b"})

(deftest uncertain-lookup-inside-bound-moves-on-a-change-outside
  (let [g (edges/graph
           {:lang "x"
            :subjects [(mk "a" :definition "m1")
                       (mk "b" :definition "m2")
                       (mk "t1-test" :test "t1")]
            :tests ["t1-test"]
            :edges [(edges/edge "t1-test" "a" :uses :body)
                    (edges/unresolved-edge "a")]
            :bounds {"t1" ["t1" "m1"]}})
        change {:rev 1 :deltas [(d-body "b")]}]
    (testing "a delta outside the bound still moves an in-bound uncertain lookup and its test"
      (is (= #{"t1-test"} (selected g change ["t1-test"]))))
    (testing "an empty change moves nothing, not even the uncertain lookup"
      (is (= #{} (selected g {:rev 1 :deltas []} ["t1-test"]))))
    (testing "an unchanged delta moves nothing"
      (is (= #{} (selected g {:rev 1 :deltas [{:id "b" :old-body "a" :new-body "a"}]}
                            ["t1-test"]))))
    (testing "why shows the in-bound uncertain lookup as the path to *"
      (is (= ["t1-test" "a" "*"] (graph/why g change "t1-test"))))))

(deftest subject-module-differs-between-graphs-is-inside-if-any-is
  (let [old (edges/graph
             {:lang "x"
              :subjects [(mk "x" :definition "m1")
                         (mk "lib" :definition "m1")
                         (mk "t1-test" :test "t1")]
              :tests ["t1-test"]
              :edges [(edges/edge "t1-test" "x" :uses :body)
                      (edges/edge "x" "lib" :uses :body)]
              :bounds {"t1" ["t1" "m1"]}})
        new (edges/graph
             {:lang "x"
              :subjects [(mk "x" :definition "m2")
                         (mk "lib" :definition "m1")
                         (mk "t1-test" :test "t1")]
              :tests ["t1-test"]
              :edges [(edges/edge "t1-test" "x" :uses :body)
                      (edges/edge "x" "lib" :uses :body)]
              :bounds {"t1" ["t1" "m1"]}})
        change {:rev 2 :deltas [(d-body "lib")]}]
    (testing "x has modules m1 and m2 across the graphs: m1 is in the bound"
      (is (= #{"t1-test"}
             (get-in (graph/select [old new] change ["t1-test"]) [:value :selected]))))
    (testing "the reverse order gives the same answer"
      (is (= #{"t1-test"}
             (get-in (graph/select [new old] change ["t1-test"]) [:value :selected]))))))

(deftest own-module-is-always-inside-its-bound
  (let [g (edges/graph
           {:lang "x"
            :subjects [(mk "h" :definition "t1")
                       (mk "lib" :definition "m1")
                       (mk "t1-test" :test "t1")]
            :tests ["t1-test"]
            :edges [(edges/edge "t1-test" "h" :uses :body)
                    (edges/edge "h" "lib" :uses :body)]
            :bounds {"t1" ["m1"]}})
        change {:rev 1 :deltas [(d-body "lib")]}]
    (testing "the bound vector does not list the test's own module t1"
      (is (= #{"t1-test"} (selected g change ["t1-test"]))))
    (testing "why follows the same rule"
      (is (= ["t1-test" "h" "lib"] (graph/why g change "t1-test"))))))

(deftest why-follows-the-bound
  (let [gr (edges/graph
            {:lang "x"
             :subjects [(mk "app" :definition "m3")
                        (mk "lib" :definition "m1")
                        (mk "t1-test" :test "t1")]
             :tests ["t1-test"]
             :edges [(edges/edge "t1-test" "app" :uses :body)
                     (edges/edge "app" "lib" :uses :body)]
             :bounds {"t1" ["t1" "m1"]}})
        change {:rev 1 :deltas [(d-body "lib")]}]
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
    (testing "a test id that no graph describes has no why"
      (is (nil? (graph/why gr change "other-test"))))))
