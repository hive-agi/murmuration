(ns murmuration.go-env-test
  "The environment of the vet step: a GOFLAGS that changes what go env prints,
  and values outside ASCII under an ASCII locale."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-build :as go-build]
            [murmuration.go-shop :as shop]
            [murmuration.run :as run]))

(defn- go-run
  "The exit code of murmuration.run in `root` and what it prints to stderr."
  [root env]
  (let [err (java.io.StringWriter.)]
    [(binding [*out* (java.io.StringWriter.) *err* err]
       (shell/with-sh-env env (run/execute (run/options []) root)))
     (str err)]))

(deftest goflags-that-change-the-output-of-go-env
  (when-let [analyzer (shop/build-analyzer!)]
    (let [wrong "package app\n\nimport \"fmt\"\n\nfunc G() { fmt.Printf(\"%d\\n\", \"x\") }\n"
          sound {"lib/lib_test.go" (shop/test-file "lib" [] "func TestA(t *testing.T) {}")
                 "app/app.go" "package app\n\nfunc F() {}\n"}]
      (doseq [[goflags files code]
              [["-changed -tags=y" (assoc sound "app/y.go" (str "//go:build y\n\n" wrong)) 1]
               ["-changed -vet=printf" sound 0]
               ["-changed -vet=off" (assoc sound "app/y.go" wrong) 0]]]
        (testing goflags
          (let [root (shop/module! analyzer files)
                env (assoc (:env @shop/go-env) "GOFLAGS" goflags)
                [found err] (go-run root env)]
            (is (= code found) err)
            (is (= (zero? code)
                   (zero? (:exit (shell/sh "go" "test" "-count=1" "./..." :dir (str root) :env env))))
                "as go test says")))))))
