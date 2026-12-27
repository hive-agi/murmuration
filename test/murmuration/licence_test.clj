(ns murmuration.licence-test
  "The jar carries a copy of the licence, because hive-build packs only the
  :src-dirs of version.edn. A copy can drift; these tests hold it in place."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest the-packaged-licence-is-the-licence
  (is (= (slurp "LICENSE") (slurp "resources/META-INF/LICENSE"))))

(deftest version-edn-names-the-licence-of-the-file
  (let [declared (get-in (edn/read-string (slurp "version.edn")) [:license :name])]
    (is (str/includes? (slurp "LICENSE")
                       (str "SPDX-License-Identifier: " declared)))))
