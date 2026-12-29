(ns murmuration.conformance
  "Does murmuration work with this dialect of Clojure? The laws are the same for
  every murmuration.dialect, one that comes with the library or one that a
  project brings:

    (is (= [] (conformance/violations my.dialect/dialect {:run? true})))

  They are tried on a small project in a temporary git repository, with source
  and tests in every extension of the dialect's :syntax:

    :specification      the map keeps murmuration.dialect/Dialect, and what is
                        made of it murmuration.language/Adapter
    :nothing-changed    no change selects no test
    :no-miss            a changed definition selects its test, the test of a
                        caller, a test that gets to it through the branch of a
                        feature that the dialect claims, and one with the branch
                        of a feature that nobody knows
    :no-waste           and no other test
  With :run?, in the runtime itself, which has to be installed:
    :features           the runtime takes the branches that the dialect claims
                        for the first reader of an extension, and those of no
                        other platform
    :green              tests that pass are a green run
    :red                a test that fails is not
    :unloadable         and neither is a run with a namespace that does not load"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.branches :as branches]
            [murmuration.adapter.dialect-project :as dialect-project]
            [murmuration.adapter.git :as git]
            [murmuration.dialect :as dialect]
            [murmuration.language :as language]
            [murmuration.run :as run])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn clojure-test-text
  "A test namespace for clojure.test."
  [{:keys [ns subject check]}]
  (str "(ns " ns "\n  (:require [clojure.test :refer [deftest is]]\n            [" subject " :as s]))\n\n"
       "(deftest holds-test (is " check "))\n"))

(defn- module
  "One namespace of the small project with its test: {:ns :source :check}, the
  source without its ns form. :needs is a namespace it requires as n."
  [prefix {:keys [name needs source check]}]
  {:ns (str prefix name)
   :source (str "(ns " prefix name (when needs (str "\n  (:require [" prefix needs " :as n])")) ")\n\n"
                source "\n")
   :check check})

(defn- modules
  "The namespaces for one extension. A branch has the feature of its place in
  `features`; `taken` says which of them the tests' own runtime takes."
  [prefix readers]
  (let [features (distinct (mapcat sort readers))
        taken (set (first readers))]
    (map (partial module prefix)
         (concat
          [{:name "price" :source "(defn total [x] (* 2 x))" :check "(= 4 (s/total 2))"}
           {:name "cart" :needs "price" :source "(defn sum [x] (n/total x))" :check "(= 6 (s/sum 3))"}
           {:name "label" :source "(defn label [x] x)" :check "(= 1 (s/label 1))"}
           {:name "tax" :source "(defn rate [] 5)" :check "(= 5 (s/rate))"}]
          (when (seq features)
            [{:name "odd" :source "(defn odd [] #?(:murmuration/unknown 1 :default 1))" :check "(= 1 (s/odd))"}
             ;; a feature the dialect does not claim but its reader has would hide a branch
             {:name "branch-of-others" :needs "tax"
              :source (str "(defn rate [] #?(" (str/join " " (mapcat #(vector % 0) (sort (remove taken branches/platforms))))
                           " :default (n/rate)))")
              :check "(= 5 (s/rate))"}])
          (map-indexed (fn [i feature]
                         {:name (str "branch" i) :needs "tax"
                          :source (str "(defn rate [] #?(" feature " (n/rate) :default 0))")
                          :check (if (taken feature) "(= 5 (s/rate))" "(number? (s/rate))")})
                       features)))))

(defn- path [dir ns-name extension]
  (str dir "/" (str/replace (str/replace ns-name "-" "_") "." "/") extension))

(defn- extension-part
  "The small project for one extension: the files, a change that keeps what they
  mean, one that does not, and the tests that the first one has to select."
  [test-text [extension readers]]
  (let [prefix (str "shop." (subs extension 1) ".")
        all (modules prefix readers)
        test-name #(str (:ns %) "-test")
        price (path "src" (str prefix "price") extension)
        tax (path "src" (str prefix "tax") extension)
        source (into {} (map (juxt :ns :source)) all)
        in-price #(str/replace (source (str prefix "price")) "(* 2 x)" %)]
    {:files (into {} (mapcat (fn [{:keys [ns source check] :as m}]
                               [[(path "src" ns extension) source]
                                [(path "test" (test-name m) extension)
                                 (test-text {:ns (test-name m) :subject ns :check check})]]))
                  all)
     :change {price (in-price "(+ x x 0)")
              tax (str/replace (source (str prefix "tax")) "[] 5" "[] (+ 2 3)")}
     :break {price (in-price "(* 3 x)")}
     :moved (set (for [m all :when (not= (str prefix "label") (:ns m))] (test-name m)))
     :still #{(str prefix "label-test")}}))

(defn- write! [root files]
  (doseq [[path text] files
          :let [f (io/file root path)]]
    (io/make-parents f)
    (spit f text)))

(defn- commit! [root]
  (git/git root "init" "-q")
  (git/git root "add" "-A")
  (git/git root "-c" "user.name=murmuration" "-c" "user.email=murmuration@localhost"
           "-c" "commit.gpgsign=false" "commit" "-q" "-m" "a small project"))

(defn- green?
  "Is a run of `names` green? One that ends with an exception is not."
  [adapter root settings names]
  (try (let [r ((:run-tests adapter) {:root root :settings settings :names names})]
         (boolean (if (map? r) (:ok? r) r)))
       (catch Exception e
         (println "murmuration.conformance:" (ex-message e))
         false)))

(defn- plan-violations
  "The laws of a plan, and the names it selects after the change."
  [adapter root parts]
  (let [plan #(set (map :ns (:run (run/plan {:root root :since "HEAD" :classpath [] :adapter adapter}))))
        before (plan)
        _ (write! root (into {} (map :change) parts))
        after (plan)
        selected (set (map str after))
        moved (into #{} (mapcat :moved) parts)
        still (into #{} (mapcat :still) parts)
        found (fn [law names] (when (seq names) [{:law law :tests (vec (sort (map str names)))}]))]
    {:names after
     :violations (vec (concat (found :nothing-changed before)
                              (found :no-miss (remove selected moved))
                              (found :no-waste (filter still selected))))}))

(defn- unloadable!
  "Write, for each extension, a test namespace that requires one that is not
  there. Returns their names."
  [root test-text extensions]
  (doall (for [extension extensions
               :let [ns-name (str "shop." (subs extension 1) ".unloadable-test")
                     file (path "test" ns-name extension)]]
           (do (write! root {file (test-text {:ns ns-name :subject "shop.nowhere" :check "(= 1 1)"})})
               (with-meta (symbol ns-name) {:file file})))))

(defn- run-violations [adapter root settings test-text extensions parts names]
  (let [law (fn [law holds?] (when-not holds? [{:law law}]))
        green? (partial green? adapter root settings)
        branch? #(or (str/includes? (str %) ".branch") (str/includes? (str %) ".odd"))
        features (filter branch? names)
        plain (remove branch? names)]
    (vec (concat
          (law :features (or (empty? features) (green? features)))
          (law :green (green? plain))
          (law :unloadable (not (green? (concat plain (unloadable! root test-text extensions)))))
          (do (write! root (into {} (map :break) parts))
              (law :red (not (green? plain))))))))

(defn violations
  "The laws that `dialect` does not keep, as maps with the :law and, for a law
  about a plan, the :tests. Empty when murmuration works with it.
    :run?        also run the tests in the runtime
    :extensions  those a test can have, all of :syntax when absent
    :settings    more of the project's murmuration.edn
    :files       more files of the project, path -> text
    :test-text   of {:ns :subject :check}: the text of a test namespace, where
                 the subject is required as s; `clojure-test-text` when absent"
  ([dialect] (violations dialect {}))
  ([dialect {:keys [run? extensions settings files test-text] :or {test-text clojure-test-text}}]
   (if-let [problems (language/problems dialect/Dialect dialect)]
     [{:law :specification :problems problems}]
     (let [adapter (dialect-project/adapter (cond-> dialect
                                              ;; asking for the classpath starts the runtime
                                              (not run?) (assoc :classpath (constantly []))))
           root (.toFile (Files/createTempDirectory "murmuration-dialect" (make-array FileAttribute 0)))
           syntax (cond-> (:syntax dialect) extensions (select-keys extensions))
           parts (map (partial extension-part test-text) syntax)
           edn (merge {:paths ["src"] :test-paths ["test"]} settings)]
       (try
         (write! root (merge files
                             {"murmuration.edn" (pr-str edn)}
                             (into {} (map :files) parts)))
         (commit! root)
         (let [{:keys [names violations]} (plan-violations adapter root parts)]
           (vec (concat (when-let [problems (language/problems language/Adapter adapter)]
                          [{:law :specification :problems problems}])
                        violations
                        (when (and run? (seq names))
                          (run-violations adapter root ((:settings adapter) root edn)
                                          test-text (keys syntax) parts names)))))
         (finally
           (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))))
