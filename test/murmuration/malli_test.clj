(ns murmuration.malli-test
  "Malli function schemas as interface text: a schema change moves the
  definition's interface and selects its dependents; a body change under an
  unchanged schema still selects every test that runs the body. A schema that
  cannot be read statically selects more, never less."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.git :as git]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "murmuration-malli" (make-array FileAttribute 0))))

(defn- analyze [files]
  (let [root (temp-dir)]
    (doseq [[path text] files
            :let [f (io/file root path)]]
      (io/make-parents f)
      (spit f text))
    (clj/analyze {:root root :paths ["src"] :test-paths ["test"]})))

(defn- subject-of [g id]
  (first (filter #(= id (:id %)) (:subjects g))))

(defn- selected [old new paths]
  (let [{:keys [change]} (git/->change {:old old :new new :paths paths
                                        :analysed? clj/source-file?})]
    (set (get-in (graph/select [old new] change
                               (distinct (mapcat edges/test-ids [old new])))
                 [:value :selected]))))

(def base
  {"src/a/schema.clj"
   "(ns a.schema)\n\n(def Item\n  [:map\n   [:x :int]])\n"
   "src/a/core.clj"
   "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema '[:=> [:cat s/Item] [:maybe :int]]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n"
   "src/a/reg.clj"
   "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h [:=> [:cat :int] :int])\n"
   "test/a/core_test.clj"
   "(ns a.core-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (c/f {:x 1}))))\n"
   "test/a/g_test.clj"
   "(ns a.g-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (c/g {:x 1}))))\n"
   "test/a/reg_test.clj"
   "(ns a.reg-test (:require [a.reg :as r] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (r/h {:x 1}))))\n"
   "test/a/u_test.clj"
   "(ns a.u-test (:require [a.core :as c] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (c/u 1))))\n"})

(deftest a-body-change-under-an-unchanged-schema-selects-the-body-tests
  (let [old (analyze base)
        new (analyze (update base "src/a/core.clj"
                             #(str/replace % "(:x x)" "(get x :x)")))
        id "clojure:a.core/f"
        o (subject-of old id)
        n (subject-of new id)]
    (testing "the schema is the same, the body moved"
      (is (some? o))
      (is (= (:interface-hash o) (:interface-hash n)))
      (is (not= (:body-hash o) (:body-hash n))))
    (testing "every test that runs the body directly or through callers is selected"
      (is (= #{"test:clojure:a.core-test"
               "test:clojure:a.g-test"
               "test:clojure:a.reg-test"}
             (selected old new ["src/a/core.clj"]))))))

(deftest a-changed-arrow-schema-moves-the-interface-and-selects-the-dependents
  (let [old (analyze base)
        new (analyze (update base "src/a/reg.clj"
                             #(str/replace % "[:=> [:cat :int] :int]"
                                           "[:=> [:cat :int :int] :int]")))
        id "clojure:a.reg/h"
        o (subject-of old id)
        n (subject-of new id)]
    (testing "the interface moves and the body does not"
      (is (some? o))
      (is (not= (:interface-hash o) (:interface-hash n)))
      (is (= (:body-hash o) (:body-hash n))))
    (testing "the m/=> form is not module text: the module body did not move"
      (is (= (:body-hash (subject-of old "clojure:a.reg"))
             (:body-hash (subject-of new "clojure:a.reg")))))
    (testing "only the dependents of h are selected"
      (is (= #{"test:clojure:a.reg-test"}
             (selected old new ["src/a/reg.clj"]))))))

(deftest a-changed-metadata-schema-moves-the-interface
  (let [old (analyze base)
        new (analyze (update base "src/a/core.clj"
                             #(str/replace % "[:maybe :int]" "[:maybe :nat-int]")))
        id "clojure:a.core/f"]
    (testing "the schema is in the interface and moves it"
      (is (not= (:interface-hash (subject-of old id))
                (:interface-hash (subject-of new id)))))
    (testing "the dependents are selected"
      (is (= #{"test:clojure:a.core-test"
               "test:clojure:a.g-test"
               "test:clojure:a.reg-test"}
             (selected old new ["src/a/core.clj"]))))))

(deftest a-schema-referenced-in-a-function-schema-is-reached
  (let [old (analyze base)
        new (analyze (update base "src/a/schema.clj"
                             #(str/replace % "[:x :int]" "[:x [:int {:min 0}]]")))]
    (testing "changing the referenced schema reaches the definitions whose schema names it"
      (is (contains? (selected old new ["src/a/schema.clj"])
                     "test:clojure:a.reg-test"))
      (is (contains? (selected old new ["src/a/schema.clj"])
                     "test:clojure:a.core-test"))
      (is (not (contains? (selected old new ["src/a/schema.clj"])
                          "test:clojure:a.u-test"))))))

(deftest an-unreadable-arrow-schema-selects-more-never-less
  (let [files (assoc base
                     "src/a/reg.clj"
                     "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h (make-schema :h))\n")
        g (analyze files)
        h-id "clojure:a.reg/h"]
    (testing "the definition is an unresolved lookup, moved by every change"
      (is (some #(and (= h-id (:from %)) (= "*" (:to %)) (:confidence %)) (:edges g))))
    (testing "a change to an unrelated definition still selects the tests of h"
      (let [new (analyze (update files "src/a/core.clj"
                                 #(str/replace % "(inc x)" "(+ 1 x)")))
            sel (selected g new ["src/a/core.clj"])]
        (is (contains? sel "test:clojure:a.u-test"))
        (is (contains? sel "test:clojure:a.reg-test"))))))

(deftest an-unreadable-metadata-schema-selects-more-never-less
  (let [files (assoc base
                     "src/a/core.clj"
                     "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema (make-schema :f)}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n")
        g (analyze files)
        f-id "clojure:a.core/f"]
    (is (some #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g)))
    (let [new (analyze (update files "src/a/core.clj"
                               #(str/replace % "(inc x)" "(+ 1 x)")))]
      (is (contains? (selected g new ["src/a/core.clj"]) "test:clojure:a.core-test")))))

(deftest a-reader-conditional-inside-an-arrow-moves-the-interface
  (let [files (-> base
                  (dissoc "src/a/reg.clj")
                  (assoc "src/a/reg.cljc"
                         "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h [:=> [:cat #?(:clj :int :cljs :string)] :int])\n"))
        old (analyze files)
        new (analyze (update files "src/a/reg.cljc"
                             #(str/replace % ":cljs :string" ":cljs :boolean")))
        id "clojure:a.reg/h"]
    (testing "the cljs branch is part of the interface text"
      (is (not= (:interface-hash (subject-of old id))
                (:interface-hash (subject-of new id)))))
    (testing "the dependents are selected"
      (is (= #{"test:clojure:a.reg-test"}
             (selected old new ["src/a/reg.cljc"]))))))

(deftest a-schema-referenced-through-a-plain-def-is-reached-to-any-depth
  (let [files (assoc base
                     "src/a/schema.clj"
                     "(ns a.schema)\n\n(def Sub [:int {:min 0}])\n\n(def Item [:map [:x Sub]])\n"
                     "src/a/core.clj"
                     "(ns a.core)\n\n(defn f [x] (:x x))\n"
                     "src/a/reg.clj"
                     "(ns a.reg\n  (:require [malli.core :as m] [a.core :as c] [a.schema :as s]))\n\n(m/=> c/f [:=> [:cat s/Item] :int])\n")
        old (analyze files)
        new (analyze (update files "src/a/schema.clj"
                             #(str/replace % "{:min 0}" "{:min 1}")))]
    (testing "changing the leaf plain def moves the definition whose schema reaches it"
      (is (contains? (selected old new ["src/a/schema.clj"])
                     "test:clojure:a.core-test")))))

(deftest a-cyclic-schema-reference-terminates
  (let [files (assoc base
                     "src/a/schema.clj"
                     "(ns a.schema)\n\n(declare B)\n\n(def A [:or B [:int]])\n\n(def B [:or A [:string]])\n"
                     "src/a/core.clj"
                     "(ns a.core)\n\n(defn f [x] (:x x))\n\n(defn g [x] (:x x))\n\n(defn u [x] (inc x))\n"
                     "src/a/reg.clj"
                     "(ns a.reg\n  (:require [malli.core :as m] [a.core :as c] [a.schema :as s]))\n\n(defn h [x] (:x x))\n\n(m/=> c/f [:=> [:cat s/A] :int])\n")
        old (analyze files)
        new (analyze (update files "src/a/schema.clj"
                             #(str/replace % "[:string]" "[:keyword]")))]
    (is (= #{"test:clojure:a.core-test" "test:clojure:a.reg-test"}
           (selected old new ["src/a/schema.clj"])))))

(deftest referred-target-and-referred-schema-are-resolved
  (let [files (assoc base
                     "src/a/reg.clj"
                     "(ns a.reg\n  (:require [malli.core :as m] [a.core :refer [f]] [a.schema :refer [Item]]))\n\n(m/=> f [:=> [:cat Item] :int])\n")
        old (analyze files)
        changed-schema (analyze (update files "src/a/reg.clj"
                                        #(str/replace % "[:cat Item]" "[:cat Item :int]")))
        changed-item (analyze (update files "src/a/schema.clj"
                                      #(str/replace % "[:x :int]" "[:x :string]")))]
    (testing "the referred target is the definition of a.core/f"
      (is (not= (:interface-hash (subject-of old "clojure:a.core/f"))
                (:interface-hash (subject-of changed-schema "clojure:a.core/f"))))
      (is (= #{"test:clojure:a.core-test" "test:clojure:a.g-test" "test:clojure:a.reg-test"}
             (selected old changed-schema ["src/a/reg.clj"]))))
    (testing "the referred schema a.schema/Item is reached"
      (is (contains? (selected old changed-item ["src/a/schema.clj"])
                     "test:clojure:a.core-test")))))

(deftest a-renamed-refer-target-is-resolved
  (let [files (assoc base
                     "src/a/reg.clj"
                     "(ns a.reg (:require [malli.core :as m] [a.core :refer [f] :rename {f ff}]))\n\n(m/=> ff [:=> [:cat :int] :int])\n")
        old (analyze files)
        new (analyze (update files "src/a/reg.clj"
                             #(str/replace % "[:cat :int]" "[:cat :int :int]")))]
    (testing "the renamed refer resolves to a.core/f"
      (is (not= (:interface-hash (subject-of old "clojure:a.core/f"))
                (:interface-hash (subject-of new "clojure:a.core/f")))))
    (testing "the tests of the renamed target are selected"
      (is (contains? (selected old new ["src/a/reg.clj"])
                     "test:clojure:a.core-test")))))

(deftest an-unreadable-token-in-an-arrow-schema-selects-more
  (doseq [[label schema] [["auto keyword" "[:=> [:cat ::kw] :int]"]
                          ["aliased auto keyword" "[:=> [:cat ::a/kw] :int]"]
                          ["custom tag" "[:=> [:cat #foo/bar 1] :int]"]]]
    (testing label
      (let [files (assoc base
                         "src/a/reg.clj"
                         (str "(ns a.reg\n  (:require [malli.core :as m] [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h " schema ")\n"))
            g (analyze files)
            h-id "clojure:a.reg/h"]
        (is (some #(and (= h-id (:from %)) (= "*" (:to %))) (:edges g))
            "the target is an unresolved lookup")
        (let [new (analyze (update files "src/a/core.clj"
                                   #(str/replace % "(inc x)" "(+ 1 x)")))]
          (is (contains? (selected g new ["src/a/core.clj"])
                         "test:clojure:a.reg-test")))))))

(deftest a-renamed-refer-in-metadata-resolves-to-the-defining-var
  (let [files (assoc base
                     "src/a/meta.clj"
                     "(ns a.meta (:require [a.schema :refer [Item] :rename {Item It}]))\n\n(defn ^{:malli/schema [:=> [:cat It] :int]} h\n  [x]\n  (:x x))\n"
                     "test/a/meta_test.clj"
                     "(ns a.meta-test (:require [a.meta :as a] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (a/h {:x 1}))))\n")
        old (analyze files)
        new (analyze (update files "src/a/schema.clj"
                             #(str/replace % "[:x :int]" "[:x :string]")))]
    (testing "the renamed schema reference reaches a.schema/Item"
      (is (contains? (selected old new ["src/a/schema.clj"])
                     "test:clojure:a.meta-test")))))

(deftest a-reader-conditional-branch-that-is-an-expression-is-unreadable
  (let [files (assoc base
                     "src/a/reg.cljc"
                     "(ns a.reg (:require [malli.core :as m] [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h [:=> [:cat #?(:clj (c/make-schema :h) :cljs :string)] :int])\n"
                     "test/a/reg_test.clj"
                     "(ns a.reg-test (:require [a.reg :as r] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 1 (r/h {:x 1}))))\n")
        files (dissoc files "src/a/reg.clj")
        g (analyze files)
        h-id "clojure:a.reg/h"]
    (testing "an expression inside a reader conditional branch is not read statically"
      (is (some #(and (= h-id (:from %)) (= "*" (:to %))) (:edges g))))
    (let [new (analyze (update files "src/a/core.clj"
                               #(str/replace % "(inc x)" "(+ 1 x)")))]
      (is (contains? (selected g new ["src/a/core.clj"])
                     "test:clojure:a.reg-test")))))

(deftest an-unknown-target-is-not-attached-to-a-schema-definition
  (let [files (assoc base
                     "src/a/miss.clj"
                     "(ns a.miss\n  (:require [malli.core :as m] [a.schema :as s]))\n\n(m/=> missing-fn [:=> [:cat s/Item] :int])\n")
        base-item (:interface-hash (subject-of (analyze base) "clojure:a.schema/Item"))
        g (analyze files)
        item-id "clojure:a.schema/Item"]
    (testing "the form is not attached to a.schema/Item: its interface does not move"
      (is (= base-item (:interface-hash (subject-of g item-id)))))
    (testing "the m/=> form stays in the module body of a.miss"
      (let [new (analyze (update files "src/a/miss.clj"
                                 #(str/replace % "[:cat s/Item]" "[:cat s/Item :int]")))]
        (is (not= (:body-hash (subject-of g "clojure:a.miss"))
                  (:body-hash (subject-of new "clojure:a.miss"))))))))

(deftest a-plain-definition-with-its-own-schema-keeps-its-other-references
  (let [files (assoc base
                     "src/a/both.clj"
                     "(ns a.both (:require [a.schema :as s]))\n\n(def ^{:malli/schema :any} Pair [:tuple s/Item s/Item])\n\n(defn ^{:malli/schema [:=> [:cat Pair] :int]} p\n  [x]\n  (count x))\n"
                     "test/a/both_test.clj"
                     "(ns a.both-test (:require [a.both :as b] [clojure.test :refer [deftest is]]))\n(deftest t (is (= 2 (b/p [1 2]))))\n")
        old (analyze files)
        new (analyze (update files "src/a/schema.clj"
                             #(str/replace % "[:x :int]" "[:x :string]")))
        p-hash #(:interface-hash (subject-of % "clojure:a.both/p"))]
    (is (not= (p-hash old) (p-hash new))
        "a.both/p's interface reaches a.schema/Item through Pair")))

(deftest every-symbol-in-a-schema-is-accounted-for
  (let [files (assoc base
                     "src/a/reg.clj"
                     "(ns a.reg (:require [malli.core :as m] [a.core :as c] [a.schema :as s]))\n\n(m/=> c/f [:=> [:cat my-pred s/Item] :int])\n")
        g (analyze files)
        f-id "clojure:a.core/f"]
    (testing "a bare symbol the analysis does not resolve leaves the schema unreadable"
      (is (some #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g))))
    (let [new (analyze (update files "src/a/schema.clj"
                               #(str/replace % "[:x :int]" "[:x :string]")))]
      (is (contains? (selected g new ["src/a/schema.clj"])
                     "test:clojure:a.core-test")))))

(deftest quoted-core-predicates-in-a-metadata-schema-are-readable
  (let [files (assoc base
                     "src/a/core.clj"
                     "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema '[:=> [:cat s/Item ifn?] pos-int?]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n")
        g (analyze files)
        f-id "clojure:a.core/f"]
    (testing "quoted core predicates are readable and give no unresolved edge"
      (is (not-any? #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g))))
    (testing "changing pos-int? to nat-int? moves the interface and selects dependents"
      (let [new (analyze (update files "src/a/core.clj"
                                 #(str/replace % "pos-int?" "nat-int?")))]
        (is (not= (:interface-hash (subject-of g f-id))
                  (:interface-hash (subject-of new f-id))))
        (is (= #{"test:clojure:a.core-test"
                 "test:clojure:a.g-test"
                 "test:clojure:a.reg-test"}
               (selected g new ["src/a/core.clj"])))))))

(deftest quoted-core-predicates-in-an-arrow-schema-are-readable
  (let [files (assoc base
                     "src/a/reg.clj"
                     "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h '[:=> [:cat ifn?] pos-int?])\n")
        g (analyze files)
        h-id "clojure:a.reg/h"]
    (testing "quoted core predicates are readable and give no unresolved edge"
      (is (not-any? #(and (= h-id (:from %)) (= "*" (:to %))) (:edges g))))
    (testing "changing pos-int? to nat-int? moves the interface and selects dependents"
      (let [new (analyze (update files "src/a/reg.clj"
                                 #(str/replace % "pos-int?" "nat-int?")))]
        (is (not= (:interface-hash (subject-of g h-id))
                  (:interface-hash (subject-of new h-id))))
        (is (= #{"test:clojure:a.reg-test"}
               (selected g new ["src/a/reg.clj"])))))))

(deftest a-quoted-unknown-symbol-stays-unreadable
  (doseq [[label file text from]
          [["metadata"
            "src/a/core.clj"
            "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema '[:=> [:cat s/Item my-pred] :int]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n"
            "clojure:a.core/f"]
           ["arrow"
            "src/a/reg.clj"
            "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h '[:=> [:cat my-pred] :int])\n"
            "clojure:a.reg/h"]]]
    (testing label
      (let [g (analyze (assoc base file text))]
        (is (some #(and (= from (:from %)) (= "*" (:to %))) (:edges g))
            "the quoted unknown symbol leaves the schema unreadable")))))

(deftest a-quoted-core-name-the-namespace-defines-stays-unreadable
  (testing "metadata"
    (let [files (assoc base
                       "src/a/core.clj"
                       "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn pos-int? [x] (int? x))\n\n(defn ^{:malli/schema '[:=> [:cat s/Item pos-int?] :int]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n")
          g (analyze files)
          f-id "clojure:a.core/f"]
      (is (some #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g)))))
  (testing "arrow"
    (let [files (assoc base
                       "src/a/reg.clj"
                       "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn ifn? [x] true)\n\n(defn h [x] (c/g x))\n\n(m/=> h '[:=> [:cat ifn?] :int])\n")
          g (analyze files)
          h-id "clojure:a.reg/h"]
      (is (some #(and (= h-id (:from %)) (= "*" (:to %))) (:edges g))))))

(deftest an-unquoted-unknown-symbol-stays-unreadable
  (let [files (assoc base
                     "src/a/core.clj"
                     "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema [:=> [:cat s/Item my-pred] :int]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n")
        g (analyze files)
        f-id "clojure:a.core/f"]
    (is (some #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g)))))

(deftest a-quoted-core-name-malli-has-no-predicate-for-stays-unreadable
  (testing "metadata"
    (let [files (assoc base
                       "src/a/core.clj"
                       "(ns a.core\n  (:require [malli.core :as m]\n            [a.schema :as s]))\n\n(defn ^{:malli/schema '[:=> [:cat s/Item] assoc]}\n  f\n  [x]\n  (:x x))\n\n(defn g [x] (f x))\n\n(defn u [x] (inc x))\n")
          g (analyze files)
          f-id "clojure:a.core/f"]
      (is (some #(and (= f-id (:from %)) (= "*" (:to %))) (:edges g))
          "assoc is not a malli predicate: the quoted schema is unreadable")))
  (testing "arrow"
    (let [files (assoc base
                       "src/a/reg.clj"
                       "(ns a.reg\n  (:require [malli.core :as m]\n            [a.core :as c]))\n\n(defn h [x] (c/g x))\n\n(m/=> h '[:=> [:cat assoc] :int])\n")
          g (analyze files)
          h-id "clojure:a.reg/h"]
      (is (some #(and (= h-id (:from %)) (= "*" (:to %))) (:edges g))
          "assoc is not a malli predicate: the quoted schema is unreadable"))))
