(ns murmuration.example-test
  "examples/shop: every row of the table in its README, on a copy."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.run :as run])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def shop (io/file "examples/shop"))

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

(defn- plan-after
  "The plan once `from` is replaced by `to` in the file at `path`."
  [path from to]
  (let [root (.toFile (Files/createTempDirectory "murmuration-shop" (make-array FileAttribute 0)))
        files (shop-files)]
    (doseq [[p text] files :let [f (io/file root p)]]
      (io/make-parents f)
      (spit f text))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "commit" "-q" "-m" "shop")
    (is (str/includes? (files path) from) "the edit applies")
    (spit (io/file root path) (str/replace (files path) from to))
    (run/plan {:root root :since "HEAD" :classpath []})))

(defn- tests-after
  "The tests planned once `from` is replaced by `to` in the file at `path`."
  [path from to]
  (set (map :ns (:run (plan-after path from to)))))

(def all '#{shop.price-test shop.cart-test shop.shipping-test shop.greeting-test})

(deftest the-table-in-the-readme
  (doseq [[path from to expected]
          [["src/shop/price.clj" "110" "120" '#{shop.price-test shop.cart-test}]
           ["src/shop/price.clj" "(:cents item)" "(get item :cents)" '#{shop.price-test shop.cart-test}]
           ["src/shop/price.clj" "[:=> [:cat schema/Item] :int]" "[:=> [:cat schema/Item] [:maybe :int]]" '#{shop.price-test shop.cart-test}]
           ["src/shop/schema.clj" ":min 0" ":min 1" '#{shop.price-test shop.cart-test}]
           ["src/shop/express.clj" "1000" "900" '#{shop.shipping-test}]
           ["src/shop/greeting.clj" "Welcome" "Hello" '#{shop.greeting-test}]
           ["VERSION" "0.1.0" "0.2.0" #{}]
           ["README.md" "ordinary" "plain" #{}]
           ["deps.edn" "0.20.4" "0.20.3" all]]]
    (testing path
      (is (= expected (tests-after path from to))))))

(deftest the-plan-reads-short
  (let [found (plan-after "src/shop/price.clj" "110" "120")]
    (testing "the quoted plan of examples/shop, shortened, the ids still in the data"
      (is (= ["1 changed file, 2 test namespaces to run, 2 skipped"
              "  shop.cart-test <- a-cart-adds-its-lines <- shop.cart/total <- shop.price/line-total <- shop.price/with-tax"
              "  shop.price-test <- a-line-with-tax <- shop.price/line-total <- shop.price/with-tax"]
             (run/lines found))))
    (testing "the ids in the data keep their language"
      (is (= "clojure:shop.price/with-tax" (last (:why (first (:run found)))))))))
