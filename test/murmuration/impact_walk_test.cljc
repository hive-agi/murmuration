(ns murmuration.impact-walk-test
  "The walk of murmuration.graph/impact visits only what the last round added.
  The walk it replaced is kept here as the reference its answers must equal
  (murmuration.graph-test and murmuration.bounds-laws-test compare the two on
  random graphs), and one layered graph holds the speed."
  (:require [clojure.test :refer [deftest is]]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(defn reference-impact
  "The old impact walk: each round scans everything reached so far."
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

(defn- now-ms []
  #?(:clj (/ (System/nanoTime) 1e6)
     :cljs (js/Date.now)))

(defn- layered-graph
  "`layers` layers of `width` subjects, each using every subject of the next
  layer."
  [layers width]
  (let [id (fn [l i] (str "s" l "-" i))]
    (edges/graph
     {:lang "x"
      :subjects (vec (for [l (range layers) i (range width)]
                       (subject/make {:id (id l i) :kind :definition :lang "x"
                                      :interface "i" :body "b"})))
      :tests []
      :edges (vec (for [l (range (dec layers)) i (range width) k (range width)]
                    (edges/edge (id l i) (id (inc l) k) :uses :body)))})))

(deftest impact-visits-only-what-the-last-round-added
  ;; The move starts in the last of 3,000 layers, so the walk needs 2,999
  ;; rounds. Scanning everything reached so far on each round (the reference)
  ;; takes tens of seconds here, the frontier about a tenth of a second.
  (let [layers 3000
        width 4
        gr (layered-graph layers width)
        change {:rev 1 :deltas [{:id (str "s" (dec layers) "-0")
                                 :old-body "a" :new-body "b"}]}
        start (now-ms)
        ids (:ids (graph/impact gr change))
        elapsed-ms (- (now-ms) start)]
    (is (= (inc (* width (dec layers))) (count ids))
        "the subject that moved and every subject of the layers above it")
    (is (< elapsed-ms 5000)
        (str "impact took " elapsed-ms " ms on " layers " layers"))))
