(ns murmuration.change-test
  "A change built from two graphs and a list of paths: every path leaves a
  trace, so a change that moved no subject is still a change."
  (:require [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]
            [murmuration.subject :as subject]))

(defn- subj [id kind file]
  (subject/make {:id id :kind kind :lang "x" :interface id :body id :file file :module "m"}))

(defn- g [subjects edge-list]
  (edges/graph {:lang "x" :subjects subjects :edges edge-list
                :tests (mapv :id (filter #(= :test (:kind %)) subjects))}))

(deftest an-analysed-path-that-moves-no-subject-still-makes-a-file-delta
  (let [a (subj "a" :definition "a.go")
        t (subj "t-test" :test "t_test.go")
        u (subj "u-test" :test "u_test.go")
        gr (g [a t u] [(edges/edge "t-test" "a" :uses)
                       (edges/unresolved-edge "t-test")
                       (edges/edge "u-test" "a" :uses)])
        {:keys [change]} (git/->change {:old gr :new gr :paths ["a.go"]
                                        :analysed? (constantly true)})]
    (testing "a comment-only change in an analysed file still leaves a file delta"
      (is (some #(= "file:a.go" (:id %)) (:deltas change)))
      (is (seq (:deltas change))))
    (testing "the uncertain test moves, the other does not"
      (let [sel (get-in (graph/select gr change ["t-test" "u-test"]) [:value :selected])]
        (is (= #{"t-test"} sel))))))

(deftest an-aside-file-is-still-a-file-delta
  (let [a (subj "a" :definition "a.go")
        t (subj "t-test" :test "t_test.go")
        gr (g [a t] [(edges/edge "t-test" "a" :uses) (edges/unresolved-edge "t-test")])
        {:keys [change]} (git/->change {:old gr :new gr :paths ["VERSION"]
                                        :analysed? (constantly false)
                                        :aside? (constantly true)})]
    (is (some #(= "file:VERSION" (:id %)) (:deltas change)))
    (is (= #{"t-test"} (get-in (graph/select gr change ["t-test"]) [:value :selected])))))
