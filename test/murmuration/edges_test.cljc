(ns murmuration.edges-test
  (:require [clojure.test :refer [deftest is testing]]
            [murmuration.edges :as edges]
            [murmuration.subject :as subject]))

(defn- subj [lang module name]
  (subject/make {:id (subject/id lang module name) :kind :definition :lang lang
                 :module module :name name :interface "x" :body "y"}))

(defn- small-graph [edges-]
  (edges/graph {:lang "clojure"
                :subjects [(subj "clojure" "a" "f") (subj "clojure" "b" "g")]
                :edges edges-
                :tests ["clojure:t"]}))

(deftest format-version-and-edn
  (testing "graph round-trips through EDN"
    (let [g (small-graph [(edges/edge "clojure:a/f" "clojure:b/g" :uses)])]
      (is (edges/valid-graph? g))
      (is (= g (edges/from-edn (edges/to-edn g))))))
  (testing "an unsupported format-version is refused"
    (is (thrown? #?(:clj Exception :cljs :default)
                 (edges/from-edn (pr-str (assoc (small-graph []) :format-version 99))))))
  (testing "reading a graph never evaluates code (#=)"
    (is (thrown? #?(:clj Exception :cljs :default)
                 (edges/from-edn "#={(do (spit \"/tmp/murmuration-pwned\" \"x\") :ok)}")))
    #?(:clj (is (not (.exists (java.io.File. "/tmp/murmuration-pwned"))))))
  (testing "a wrong shape is refused"
    (is (thrown? #?(:clj Exception :cljs :default)
                 (edges/from-edn (pr-str {:format-version 1}))))))

(deftest bounds-key-optional-and-kept
  (let [bounded (edges/graph {:lang "clojure"
                              :subjects [(subj "clojure" "a" "f")]
                              :edges []
                              :bounds {"m1" ["m1" "m2"]}})]
    (testing "a graph carries an optional :bounds map from module to modules"
      (is (= {"m1" ["m1" "m2"]} (:bounds bounded)))
      (is (edges/valid-graph? bounded))
      (is (= bounded (edges/from-edn (edges/to-edn bounded)))))
    (testing "the format version stays 1 and a graph without :bounds is still valid"
      (is (= 1 (:format-version bounded)))
      (is (= 1 (:format-version (small-graph []))))
      (is (edges/valid-graph? (small-graph [])))
      (is (not (contains? (small-graph []) :bounds))))
    (testing "a wrong :bounds shape is refused"
      (is (not (edges/valid-graph? (assoc (small-graph []) :bounds "m1"))))
      (is (not (edges/valid-graph? (assoc (small-graph []) :bounds {"m1" 3})))))))

(deftest star-edges-have-one-form-each
  (testing "V -> * :names-at-run-time is the unresolved lookup"
    (is (edges/valid-graph? (small-graph [(edges/unresolved-edge "clojure:a/f")]))))
  (testing "* -> V :affects-all is the trigger"
    (is (edges/valid-graph? (small-graph [(edges/affects-all-edge "clojure:a/f")]))))
  (testing "V -> * :affects-all is refused"
    (is (not (edges/valid-graph? (small-graph [(edges/edge "clojure:a/f" "*" :affects-all)])))))
  (testing "* -> V :names-at-run-time is refused"
    (is (not (edges/valid-graph? (small-graph [(edges/edge "*" "clojure:a/f" :names-at-run-time)])))))
  (testing "an edge * -> * is refused"
    (is (not (edges/valid-graph? (small-graph [(edges/edge "*" "*" :affects-all)])))))
  (testing "any other edge to * is refused"
    (doseq [k [:uses :requires :implements :reads-resource]]
      (is (not (edges/valid-graph? (small-graph [(edges/edge "clojure:a/f" "*" k)])))
          (str "edge to * with kind " k " must be refused"))))
  (testing ":affects-all only from *"
    (is (not (edges/valid-graph? (small-graph [(edges/edge "clojure:a/f" "clojure:b/g" :affects-all)]))))))

(deftest unresolved-is-not-affects-all
  (let [g (small-graph [(edges/unresolved-edge "clojure:a/f")])]
    (testing "one unresolved lookup is an edge to *, not a whole-domain mark"
      (is (not (edges/affects-all? g)))
      (is (= ["clojure:a/f"] (map :from (:edges g))))))
  (let [g (small-graph [])]
    (testing "the whole-domain marks"
      (is (edges/affects-all? (assoc g :affects-all? true)))
      (is (edges/affects-all? (assoc g :unresolved ["src/unparsed.clj"]))))
    (testing "an :affects-all edge is a trigger, not a whole-domain mark by itself"
      (is (not (edges/affects-all? (small-graph [(edges/affects-all-edge "clojure:a/f")])))))))

(deftest implements-is-two-edges
  (let [two (edges/implements-edges "clojure:caller" "clojure:impl")]
    (is (= 2 (count two)))
    (is (= #{"clojure:caller" "clojure:impl"} (set (map :from two))))
    (is (every? #(= :implements (:kind %)) two))
    (is (edges/valid-graph?
         (edges/graph {:lang "clojure"
                       :subjects [(subject/make {:id "clojure:caller" :kind :module
                                                  :lang "clojure" :interface "x" :body "y"})
                                  (subject/make {:id "clojure:impl" :kind :module
                                                 :lang "clojure" :interface "x" :body "y"})]
                       :edges two}))
        "both edges are valid edge maps of the graph schema")))

(deftest test-ids-are-distinct
  (let [g (edges/graph {:lang "clojure"
                        :subjects [(subject/make {:id "clojure:t" :kind :test
                                                   :lang "clojure" :interface "" :body ""})]
                        :edges []
                        :tests ["clojure:t"]})]
    (is (= ["clojure:t"] (edges/test-ids g)))))
