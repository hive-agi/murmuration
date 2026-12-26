(ns murmuration.answer-test
  (:require [clojure.test :refer [deftest is]]
            [murmuration.answer :as answer]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(deftest explain-never-says-safe-alone
  (let [ans {:value {:selected #{"t1"} :skipped #{"t2" "t3"} :unresolved #{}}
             :strength :assumed
             :witness {:affects-all? false}}]
    (is (= "assumed: 1 selected, 2 skipped, 0 unresolved; assumed from static analysis, not proven safe"
           (answer/explain ans))))
  (is (re-find #"selected all" (answer/explain {:value {:selected #{"t"} :skipped #{} :unresolved #{}}
                                                 :strength :assumed
                                                 :witness {:affects-all? true}}))))
