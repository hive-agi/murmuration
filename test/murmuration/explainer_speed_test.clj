(ns murmuration.explainer-speed-test
  "The explainer keeps one path per state [id interface?] in a level, not one
  path per path: a layered graph where each subject uses 10 of the next layer
  must be explained fast."
  (:require [clojure.test :refer [deftest is]]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(defn- s [id kind]
  (subject/make {:id id :kind kind :lang "x" :interface id :body id}))

(deftest explainer-keeps-one-path-per-state
  ;; 6 layers of 200 subjects, each subject using 10 of the next layer, and
  ;; 1,000 tests on the bottom layer. Without one path per state the frontier
  ;; grows by a factor of 10 per layer.
  (let [layers 6
        per-layer 200
        edges-per 10
        n-tests 1000
        s-id (fn [l i] (str "s" l "-" i))
        t-id (fn [i] (str "t" i))
        layer-edges (vec (for [l (range (dec layers))
                               i (range per-layer)
                               k (range edges-per)]
                           (edges/edge (s-id l i)
                                       (s-id (inc l) (mod (+ i k) per-layer))
                                       :uses)))
        test-edges (vec (for [i (range n-tests)]
                          (edges/edge (t-id i) (s-id 0 (mod i per-layer)) :uses)))
        gr (edges/graph {:lang "x"
                         :subjects (vec (concat
                                         (for [l (range layers) i (range per-layer)]
                                           (s (s-id l i) :definition))
                                         (for [i (range n-tests)]
                                           (s (t-id i) :test))))
                         :tests (mapv t-id (range n-tests))
                         :edges (into layer-edges test-edges)})
        change {:rev 1 :deltas [{:id (s-id (dec layers) 0)
                                 :old-body "a" :new-body "b"}]}]
    (is (edges/valid-graph? gr))
    (let [t0 (System/nanoTime)
          explain (graph/explainer gr change)
          found (mapv explain (map t-id (range n-tests)))
          elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
      (is (some some? found))
      (is (< elapsed-ms 5000)
          (str "explaining " n-tests " tests took " (long elapsed-ms) " ms")))))
