(ns murmuration.cognitect-test
  "murmuration.adapter.cognitect: the pure decision first, then the acceptance
  list on a copy of examples/shop. The runner is a stand-in that records what
  it is asked to run, so no shop test namespace is loaded here."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.adapter.cognitect :as cognitect])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def shop (io/file "examples/shop"))

(def state {:tree "aaaa" :aliases [:test] :java "27" :murmuration "0.1.0" :classpath "c1"})

(defn- decide [m]
  (cognitect/decide (merge {:options {} :candidates '[a-test b-test]
                            :env {} :recorded state :baseline state
                            :state (assoc state :tree "newtree")
                            :plan {:run [{:ns 'a-test :why []}] :skip '[b-test]
                                   :all? nil :because []}}
                           m)))

(deftest the-decision-is-pure
  (testing "a usable baseline runs what the plan selects and may record"
    (is (= {:mode :select :delegate? false :run '[a-test] :skip '[b-test]
            :record? true :state (assoc state :tree "newtree")}
           (dissoc (decide {}) :lines))
        "the state recorded is the one computed before the run")
    (is (= ["murmuration: 1 of 2 test namespaces, 1 not reached by the change since the last green run"]
           (:lines (decide {})))))
  (testing "with no baseline, or one that no longer applies, all run and record"
    (doseq [m [{:baseline nil :recorded nil} {:baseline nil}]]
      (is (= '[a-test b-test] (:run (decide m))))
      (is (true? (:record? (decide m))))
      (is (false? (:delegate? (decide m)))))
    (is (= ["murmuration: all 2 test namespaces, no baseline recorded yet"]
           (:lines (decide {:baseline nil :recorded nil}))))
    (is (= ["murmuration: all 2 test namespaces, the recorded baseline no longer applies (java, murmuration)"]
           (:lines (decide {:baseline nil :recorded (assoc state :java "17", :murmuration "0.0.9")})))))
  (testing "a plan that marks everything records nothing extra and says why"
    (let [d (decide {:plan {:run [{:ns 'a-test :why []} {:ns 'b-test :why []}] :skip []
                             :all? "change marked affects-all" :because ["data.edn"]}})]
      (is (= '[a-test b-test] (:run d)))
      (is (= ["murmuration: all 2 test namespaces, everything runs: change marked affects-all data.edn"]
             (:lines d)))))
  (testing "a namespace the user names with -n, -r or -v runs and nothing is recorded"
    (let [d (decide {:options {:namespace '#{b-test}} :candidates '[b-test]})]
      (is (= '[b-test] (:run d)))
      (is (false? (:record? d))))
    (let [d (decide {:options {:namespace-regex #{#"b.*"}} :candidates '[b-test]})]
      (is (= '[b-test] (:run d)))
      (is (false? (:record? d))))
    (let [d (decide {:options {:var '#{b-test/t}} :candidates '[b-test]})]
      (is (= '[b-test] (:run d)))
      (is (false? (:record? d))))
    (let [d (decide {:options {:var '#{a-test/t}} :candidates '[a-test]})]
      (is (= '[a-test] (:run d)))
      (is (false? (:record? d)))))
  (testing "-i, -e and -d narrow a run too"
    (doseq [opt [:include :exclude :dir]]
      (is (false? (:record? (decide {:options {opt #{:x}}}))))))
  (testing "MURMURATION=off delegates the original options and records nothing"
    (let [d (decide {:env {"MURMURATION" "off"}})]
      (is (true? (:delegate? d)))
      (is (false? (:record? d)))
      (is (= ["murmuration: all 2 test namespaces, MURMURATION=off"] (:lines d)))))
  (testing "CI runs everything unless MURMURATION=on"
    (let [d (decide {:env {"CI" "true"}})]
      (is (true? (:delegate? d)))
      (is (false? (:record? d))))
    (is (false? (:delegate? (decide {:env {"CI" "true" "MURMURATION" "on"}}))))
    (is (= '[a-test] (:run (decide {:env {"CI" "true" "MURMURATION" "on"}})))))
  (testing "a failure of murmuration runs everything in one line and records nothing"
    (let [d (decide {:failure "git failed: not a repository"})]
      (is (= '[a-test b-test] (:run d)))
      (is (false? (:delegate? d)))
      (is (false? (:record? d)))
      (is (nil? (:state d)))
      (is (= ["murmuration: all 2 test namespaces, murmuration failed, running everything: git failed: not a repository"]
             (:lines d)))))
  (testing "nothing selected runs nothing"
    (let [d (decide {:plan {:run [] :skip '[a-test b-test] :all? nil :because []}})]
      (is (= [] (:run d)))
      (is (= ["murmuration: 0 of 2 test namespaces, 2 not reached by the change since the last green run"]
             (:lines d))))))

;; ------------------------------------------------------------------ shop

(defn- shop-files []
  (let [root (.toPath shop)]
    (into {} (for [^java.io.File f (file-seq shop)
                   :let [path (str (.relativize root (.toPath f)))]
                   :when (and (.isFile f) (not (str/starts-with? path ".")))]
               [path (slurp f)]))))

(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root)
                                  "-c" "user.name=t" "-c" "user.email=t@example.invalid"
                                  "-c" "commit.gpgsign=false" args)]
    (when-not (zero? exit) (throw (ex-info err {:args args})))))

(defn- shop-copy!
  "examples/shop in a temporary directory, a git repository whose last commit is
  the shop as it is; returns [root files]."
  []
  (let [root (.toFile (Files/createTempDirectory "murmuration-cognitect"
                                                 (make-array FileAttribute 0)))
        files (shop-files)]
    (doseq [[p text] files :let [f (io/file root p)]]
      (io/make-parents f)
      (spit f text))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "shop")
    [root files]))

(defn- execute!
  [root args & {:keys [env fail? during]}]
  (let [calls (atom [])
        runner (fn [opts]
                 (swap! calls conj opts)
                 (when during (during))
                 (if fail? {:fail 1 :error 0} {:pass 1 :fail 0 :error 0}))
        code (atom nil)
        out (with-out-str
              (reset! code (cognitect/execute args (or env {}) root runner)))]
    {:code @code
     :out out
     :calls @calls
     :ran (cond
            (empty? @calls) #{}
            (contains? (first @calls) :namespace) (set (:namespace (first @calls)))
            :else :delegated)}))

(def all '#{shop.price-test shop.cart-test shop.shipping-test shop.greeting-test})

(defn- edit! [root files path from to]
  (is (str/includes? (files path) from) "the edit applies")
  (spit (io/file root path) (str/replace (files path) from to)))

(deftest acceptance-on-a-copy-of-shop
  (let [[root files] (shop-copy!)
        baseline-file (baseline/record-file root)
        tree-of (fn [] (baseline/current-tree root))]
    (testing "first run is full and records"
      (is (nil? (baseline/load root)))
      (let [{:keys [code ran out]} (execute! root [])]
        (is (= 0 code))
        (is (= :delegated ran) "no baseline: the runner is given its own options")
        (is (re-find #"murmuration: all 4 test namespaces" out))
        (is (some? (baseline/load root)))
        (is (= (tree-of) (:tree (baseline/load root))))
        (is (.isFile baseline-file))))
    (testing "no edit then runs nothing and exits 0"
      (let [{:keys [code ran out]} (execute! root [])]
        (is (= 0 code))
        (is (= #{} ran))
        (is (re-find #"murmuration: 0 of 4 test namespaces" out))))
    (testing "the tax edit runs cart-test and price-test; failing records nothing"
      (edit! root files "src/shop/price.clj" "110" "120")
      (let [before (slurp baseline-file)
            {:keys [code ran out]} (execute! root [] :fail? true)]
        (is (= 1 code))
        (is (= '#{shop.cart-test shop.price-test} ran))
        (is (re-find #"murmuration: 2 of 4 test namespaces, 2 not reached" out))
        (is (= before (slurp baseline-file)) "nothing recorded on a failing run"))
      (testing "the next run still selects the failing test"
        (let [{:keys [code ran]} (execute! root [] :fail? true)]
          (is (= 1 code))
          (is (= '#{shop.cart-test shop.price-test} ran)))))
    (testing "-n on a skipped namespace runs it and records nothing"
      (spit (io/file root "src/shop/price.clj") (files "src/shop/price.clj"))
      (let [before (slurp baseline-file)
            {:keys [code ran out]} (execute! root ["-n" "shop.shipping-test"])]
        (is (= 0 code))
        (is (= '#{shop.shipping-test} ran))
        (is (re-find #"murmuration: 1 of 1 test namespaces, 0 not reached" out))
        (is (= before (slurp baseline-file))
            "a narrowed run records nothing")))
    (testing "an untracked new test file runs"
      (spit (io/file root "test/shop/extra_test.clj")
            "(ns shop.extra-test (:require [clojure.test :refer [deftest is]]))\n(deftest t (is true))\n")
      (let [{:keys [code ran]} (execute! root [])]
        (is (= 0 code))
        (is (= '#{shop.extra-test} ran)))
      (io/delete-file (io/file root "test/shop/extra_test.clj") true))
    (testing "a broken clj-kondo analysis runs everything"
      (spit (io/file root "src/shop/broken.clj") "(ns shop.broken)\n(defn f [\n")
      (let [{:keys [code ran out]} (execute! root [])]
        (is (= 0 code))
        (is (= all ran))
        (is (re-find #"everything runs" out)))
      (io/delete-file (io/file root "src/shop/broken.clj") true))
    (testing "MURMURATION=off runs everything"
      (let [{:keys [code ran out]} (execute! root [] :env {"MURMURATION" "off"})]
        (is (= 0 code))
        (is (= :delegated ran))
        (is (re-find #"MURMURATION=off" out))))
    (testing "a file saved while the tests run is not recorded as green"
      (let [{:keys [code]} (execute! root [] :during #(edit! root files "src/shop/price.clj" "110" "120"))]
        (is (= 0 code) "the run itself was green")
        (let [{:keys [code ran]} (execute! root [] :fail? true)]
          (is (= 1 code))
          (is (= '#{shop.cart-test shop.price-test} ran)
              "the edit made during the run is selected next time"))
        (spit (io/file root "src/shop/price.clj") (files "src/shop/price.clj"))))
    (testing "murmuration failing says so and runs everything"
      (let [git-dir (io/file root ".git")
            gone (io/file (str root) ".git-away")]
        (is (.renameTo git-dir gone))
        (try
          (let [{:keys [code ran out]} (execute! root [])]
            (is (= 0 code))
            (is (= :delegated ran))
            (is (re-find #"murmuration failed, running everything" out)))
          (finally (.renameTo gone git-dir)))))))
