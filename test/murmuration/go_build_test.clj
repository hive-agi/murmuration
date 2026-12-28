(ns murmuration.go-build-test
  "The command lines of go build and of a long go test, with the shell stood in."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-project :as go]
            [murmuration.go-shop :as shop]))

(deftest the-whole-module-is-compiled-with-the-same-build
  (let [calls (atom [])
        compile (fn [settings answer]
                  (reset! calls [])
                  (let [err (java.io.StringWriter.)]
                    (with-redefs [shell/sh (fn [& args]
                                             (swap! calls conj (vec args))
                                             (if (instance? Exception answer) (throw answer) answer))]
                      (binding [*err* err]
                        [((:compile go/adapter) {:root "/repo" :settings settings}) (str err)]))))]
    (testing "the tags and the build flags, and no file is written"
      (is (= [{:ok? true} ""]
             (compile {:tags ["a" "b"]
                       :go-flags ["-short" "-race" "-ldflags" "-s -w" "-gcflags=all=-N" "-run=X" "-args" "-asan"]}
                      {:exit 0 :out "" :err "go: downloading x\n"})))
      (is (= [["go" "build" "-buildvcs=false" "-tags" "a,b" "-race" "-ldflags" "-s -w" "-gcflags=all=-N"
               "-o" "/dev/null" "./..." :dir "/repo"]]
             @calls)))
    (testing "a package that does not compile is named"
      (let [[result err] (compile {:tags [] :go-flags []}
                                  {:exit 1 :out "" :err "# m/cmd/app\ncmd/app/main.go:3:15: declared and not used: x\n"})]
        (is (false? (:ok? result)))
        (is (str/includes? err "cmd/app/main.go:3:15"))
        (is (str/includes? err "murmuration: the module does not compile: m/cmd/app\n"))))
    (testing "go that cannot be started is no green build"
      (is (false? (:ok? (first (compile {:tags [] :go-flags []} (java.io.IOException. "no go")))))))))

(deftest the-tags-of-goflags-stay-beside-that-of-race
  (let [tags (fn [settings]
               (let [seen (atom nil)]
                 (with-redefs [shell/sh (fn [& args]
                                          (if (= "go" (first args))
                                            {:exit 0 :out "-v '-tags=integration,db'\n" :err ""}
                                            (do (reset! seen (second (drop-while #(not= "-tags" %) args)))
                                                {:exit 0 :out (slurp shop/fixture) :err ""})))]
                   ((:analyze go/adapter) {:root "/repo" :settings (assoc settings :analyzer ["a"])}))
                 @seen))]
    (is (= "integration,db,race" (tags {:tags [] :go-flags ["-race"]})))
    (is (= "own,race" (tags {:tags ["own"] :go-flags ["-race"]})) "go test gets -tags own")
    (is (= "" (tags {:tags [] :go-flags []})) "the analyzer reads GOFLAGS itself")))

(deftest a-pattern-that-is-too-long-becomes-several-calls
  (let [names (for [i (range 6000)] (format "TestÄnderung_with_a_name_that_says_what_it_proves_%04d" i))
        calls (atom [])
        run (fn [lost]
              (reset! calls [])
              (with-redefs [shell/sh (fn [& args]
                                       (let [pattern (second (drop-while #(not= "-run" %) args))
                                             asked (str/split (subs pattern 2 (- (count pattern) 2)) #"\|")]
                                         (swap! calls conj {:pattern pattern :asked asked})
                                         {:exit 0 :err ""
                                          :out (str/join "\n" (for [n (remove lost asked)]
                                                                (format "{\"Action\":\"pass\",\"Package\":\"m/l\",\"Test\":\"%s\"}" n)))}))]
                (binding [*err* (java.io.StringWriter.)]
                  ((:run-tests go/adapter)
                   {:root "/repo" :settings {:go-flags [] :tags []} :plan {}
                    :names (map #(symbol nil (str "m/l." %)) names)}))))]
    (is (true? (:ok? (run #{}))))
    (is (< 1 (count @calls) 10))
    (is (every? #(< (count (.getBytes ^String (:pattern %) "UTF-8")) 131072) @calls)
        "Linux refuses a longer argument")
    (is (= (sort names) (sort (mapcat :asked @calls))) "no test is lost and none runs twice")
    (is (= [(str "m/l." (last names))] (:missing (run #{(last names)}))))))
