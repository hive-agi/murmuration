(ns murmuration.causes-test
  "The plan says why a test runs on every change, and what made everything run,
  as lines and as data."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-project :as go]
            [murmuration.causes :as causes]
            [murmuration.edges :as edges]
            [murmuration.go-shop :as shop]
            [murmuration.run :as run]))

(def ^:private computed "os.ReadFile of a computed path, report/report_test.go:43")

(defn- plan-after
  "The plan of a copy of shop-go once `edit` (path -> text) is written over it;
  the analyzer answers `new-text` for the working tree."
  [edit & [new-text]]
  (let [{:keys [root]} (shop/copy! {"murmuration.edn" "{:aside [\"NOTES.md\"]}"})]
    (doseq [[path text] edit] (shop/put-file! root path text))
    (shop/with-stub-shell {:new-text new-text}
      #(run/plan {:root root :since "HEAD" :classpath []}))))

(defn- as-json [found]
  (json/parse-string (json/generate-string (run/plan-data found)) true))

(deftest the-graph-keeps-the-reasons
  (let [g (go/->graph (go/parse-json (slurp shop/fixture)))
        id "test:go:shop-go/report_test.TestReceiptComputed"]
    (is (= {id [computed]} (:uncertain g)))
    (is (= g (edges/from-edn (edges/to-edn g))))
    (testing "an analyzer that gives none is still read"
      (let [g (go/->graph (go/parse-json (json/generate-string (dissoc (shop/fixture-map) "uncertain"))))]
        (is (edges/valid-graph? g))
        (is (not (contains? g :uncertain)))))
    (testing "another shape is refused"
      (is (not (edges/valid-graph? (assoc g :uncertain {id computed})))))))

(deftest a-test-that-every-change-selects-says-why
  (let [found (plan-after {"NOTES.md" "x\n"})]
    (is (= ["1 changed file, 1 test to run, 8 skipped"
            "  shop-go/report.TestReceiptComputed <- *"
            "runs on every change:"
            (str "  " computed)
            "    1 test: shop-go/report.TestReceiptComputed"]
           (run/lines found)))
    (is (= [{:cause computed :tests ["shop-go/report.TestReceiptComputed"]}]
           (:always (as-json found)))))
  (testing "nothing changed: no test runs and no cause is named"
    (let [found (plan-after {})]
      (is (= ["0 changed files, 0 tests to run, 9 skipped"] (run/lines found)))
      (is (= [] (:always (as-json found)))))))

(deftest what-made-everything-run-is-named-in-both-forms
  (testing "a file that nothing explains"
    (let [found (plan-after {"data.cfg" "x\n"})]
      (is (= "everything runs: change marked affects-all data.cfg" (second (run/lines found))))
      (is (= ["change marked affects-all" ["data.cfg"]] ((juxt :all? :because) (as-json found))))
      (is (= [] (:always (as-json found))) "every test runs for that reason")))
  (testing "a file that moves everything by an edge, named once"
    (let [found (plan-after {"go.mod" "module shop-go\n\ngo 1.24\n\n// touched\n"}
                            (shop/edit-subject "file:go.mod" "other"))]
      (is (= ["go.mod"] (:because (as-json found))))
      (is (str/ends-with? (second (run/lines found)) " go.mod"))))
  (testing "a part of the project does not run everything"
    (is (= [] (:because (as-json (plan-after {"NOTES.md" "x\n"})))))))

(deftest equal-causes-are-one
  (let [entry (fn [test & path] {:ns (symbol test) :why (vec (cons (str "test:l:" test) path))})
        new {:uncertain {"l:load" ["reads b" "reads a"] "test:l:t9" ["starts a program"]}}
        always (fn [old run] (causes/always [old new] run))]
    (is (= [{:cause "reads a" :tests ["t1" "t2"]}
            {:cause "reads b" :tests ["t1" "t2"]}
            {:cause "starts a program" :tests ["t9"]}]
           (always {} [(entry "t9" "*") (entry "t2" "l:load" "*") (entry "t1" "l:x" "l:load" "*")
                       (entry "t3" "l:load") {:ns 't4 :why nil} (entry "t5" "l:no-reason" "*")])))
    (testing "a cause that is only in the old graph says so; one of now wins"
      (is (= [{:cause "gone (before the change)" :tests ["t1"]}]
             (always {:uncertain {"l:gone" ["gone"]}} [(entry "t1" "l:gone" "*")])))
      (is (= ["reads a" "reads b"]
             (map :cause (always {:uncertain {"l:load" ["reads c"]}} [(entry "t1" "l:load" "*")])))))
    (testing "the lines name a few of many tests"
      (is (= ["runs on every change:" "  c" "    7 tests: a, b, c, d, e and 2 more"]
             (causes/lines [{:cause "c" :tests ["a" "b" "c" "d" "e" "f" "g"]}] "test" "tests")))
      (is (nil? (causes/lines [] "test" "tests"))))))

(deftest a-trigger-that-moved
  (let [graph {:edges [(edges/affects-all-edge "file:build") (edges/affects-all-edge "l:settings")
                       (edges/affects-all-edge "file:other") (edges/edge "l:a" "l:b" :uses)]}]
    (is (= ["build" "l:settings"]
           (causes/moved-triggers [graph graph] {:deltas [{:id "l:settings"} {:id "file:build"} {:id "l:b"}]})))))

(deftest the-real-analyzer-gives-the-reason
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root]} (shop/copy! {"murmuration.edn" (pr-str {:analyzer [analyzer] :aside ["NOTES.md"]})})]
      (is (.isDirectory (io/file root "report")))
      (shop/put-file! root "NOTES.md" "x\n")
      (is (= [{:cause computed :tests ["shop-go/report.TestReceiptComputed"]}]
             (:always (run/plan {:root root :since "HEAD" :classpath []})))))))
