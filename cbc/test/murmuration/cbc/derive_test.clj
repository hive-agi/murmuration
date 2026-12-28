(ns murmuration.cbc.derive-test
  "Tests of the CbC derivation side: the fixed-n refinement trees, their side
  conditions, the kit's bounded check up to n=2, and the kit's kernel proof
  for n=1 (when the :cbc-prove alias is on the classpath)."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-domain.examples.refine :as rf]
            [hive-domain.expr :as expr]
            [murmuration.cbc.derive :as d]
            [murmuration.cbc.core :as cbc]))

(deftest tree-is-hole-free-and-complete
  (testing "for n = 1 the derivation has the four steps and no hole"
    (let [t (d/triple 1)]
      (is (rf/complete? t))
      (is (empty? (rf/holes t)))
      (is (= :case (first (:stmt t))))
      (is (= 9 (count (d/side-conditions 1))))))
  (testing "for n = 2 likewise"
    (is (rf/complete? (d/triple 2)))
    (is (= 9 (count (d/side-conditions 2))))))

(deftest bounded-check-holds-up-to-two-subjects
  (testing "n = 1: all 9 side conditions hold on every valuation of their variables"
    (let [r (d/bounded-check 1)]
      (is (= 9 (:condition-count r)))
      (is (empty? (:failed r)))
      (is (pos? (:valuations r)))))
  (testing "n = 2: all 9 side conditions hold on every valuation of their variables"
    (let [r (d/bounded-check 2)]
      (is (= 9 (:condition-count r)))
      (is (empty? (:failed r)))
      (is (> (:valuations r) 30000)))))

(deftest lowered-n1-function-is-plain-select-on-one-subject
  (let [ex (d/expansion 'cbc-select-n1 1)
        ns-sym (create-ns 'murmuration.cbc.derive-test.generated)
        f (binding [*ns* ns-sym]
            (clojure.core/refer-clojure)
            (eval (:form ex))
            (ns-resolve ns-sym 'cbc-select-n1))]
    (doseq [a [0 1] c [0 1] e [0 1] t [0 1]]
      (let [expected (cbc/select-plain
                      {:edges (if (= 1 e) [{:from :s0 :to :s0}] [])
                       :changed (if (= 1 c) [:s0] [])
                       :tests (if (= 1 t) [:s0] [])
                       :flag? (= 1 a)})
            got (f a c e t)
            sel (if (= 1 (bit-and got 1)) #{:s0} #{})
            skip (if (= 1 (bit-and (bit-shift-right got 1) 1)) #{:s0} #{})]
        (is (= expected {:selected sel :skipped skip :unresolved #{}})
            (str "n=1 inputs " [a c e t]))))))

(deftest kernel-proves-n1-side-conditions
  (let [proof (try
                (require '[hive-domain.proof :as proof]
                         '[hive-domain.tools :as tools])
                (find-ns 'hive-domain.proof)
                (catch Throwable _unavailable nil))]
    (if-not proof
      (is false "nothing was proven: start with the aliases :test:cbc:cbc-prove")
      (let [tools (find-ns 'hive-domain.tools)
            ports ((ns-resolve tools 'ansatz-ports)
                   (doto (java.io.File/createTempFile "cbc-store" "")
                     (.delete)))
            backend ((ns-resolve proof 'ansatz-backend) ports)
            obs (rf/obligations (d/domain-spec 1) (d/triple 1))]
        (is (some? ports) "kernel ports available")
        (is (= 9 (count obs)) "every side condition is handed to the kernel")
        (doseq [[id o] (sort-by (comp str key) obs)]
          (let [r ((ns-resolve proof 'attempt) backend o)]
            (is (= :proven (:status r))
                (str id " was " (:status r) " " (:reason r)
                     " " (pr-str (:refusal r))))))))))
