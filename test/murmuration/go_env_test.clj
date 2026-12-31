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

(def ^:private go-stand-in
  "A go that answers go env from a file of the module, and writes what go vet
  gets from the environment into another."
  (str "#!/bin/sh\n"
       "case \"$1\" in\n"
       "env) cat goflags.json ;;\n"
       "test) echo '/go/tool/vet -printf $WORK/b001/vet.cfg' >&2 ;;\n"
       "vet) printf '%s\\n%s\\n' \"$GIVEN\" \"$GOFLAGS\" > seen ;;\n"
       "esac\n"))

(deftest values-outside-ascii-under-an-ascii-locale
  (when-not go-build/windows?
    (let [dir (shop/temp-dir "murmuration-go-locale")
          path #(str (io/file dir %))
          module (fn [nm goflags]
                   (shop/put-file! dir (str nm "/goflags.json") (json/generate-string {:GOFLAGS goflags}))
                   (path nm))
          roots [(module "changed" "-fix -tags=a") (module "kept" "-tags=\u00e9") (module "both" "-fix -tags=\u00e9")]
          seen #(let [f (io/file dir % "seen")] (when (.exists f) (str/split-lines (slurp f))))]
      (shop/put-file! dir "bin/go" go-stand-in)
      (.setExecutable (io/file dir "bin/go") true)
      (shop/put-file! dir "ask.clj"
                      (str "(require 'murmuration.adapter.go-build)\n"
                           "(doseq [root " (pr-str roots) "]\n"
                           "  (println (:outcome (murmuration.adapter.go-build/compile-module\n"
                           "                      {:root root :settings {:tags [] :go-flags []}}))))\n"
                           "(shutdown-agents)\n"))
      ;; sh writes the bytes, since this JVM may itself run under an ASCII locale
      (let [{:keys [out err]}
            (shell/sh "sh" "-c"
                      (str "GIVEN=$(printf 'caf\\303\\251') GOFLAGS=$(printf -- '-tags=\\303\\251')"
                           " LC_ALL=C PATH=\"$1:$PATH\" exec \"$2\" -Xmx256m -cp \"$3\" clojure.main \"$4\"")
                      "sh" (path "bin") (str (io/file (System/getProperty "java.home") "bin" "java"))
                      (System/getProperty "java.class.path") (path "ask.clj"))]
        (is (= ["caf\u00e9" "-tags=a"] (seen "changed")) "only GOFLAGS is another one")
        (is (= ["caf\u00e9" "-tags=\u00e9"] (seen "kept")) "nothing to take out: GOFLAGS is not touched")
        (is (nil? (seen "both")) "go does not get a GOFLAGS that this locale cannot write")
        (is (= [":green" ":green" ":not-run"] (str/split-lines out)) err)
        (is (str/includes? err "the locale cannot write the characters in GOFLAGS"))))))
