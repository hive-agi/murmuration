(ns murmuration.go-build-test
  "The command lines that compile the module and of a long go test, with the
  shell stood in."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-project :as go]
            [murmuration.go-shop :as shop]))

(defn- compiling
  "Compile the module /repo with `settings`, each go command answered by
  `answer`, a function of its arguments: {:result :err :calls}."
  [settings answer]
  (let [calls (atom [])
        err (java.io.StringWriter.)
        result (with-redefs [shell/sh (fn [& args]
                                        (swap! calls conj (vec args))
                                        (merge {:exit 0 :out "" :err ""} (answer (vec args))))]
                 (binding [*err* err]
                   ((:compile go/adapter) {:root "/repo" :settings settings})))]
    {:result result :err (str err) :calls @calls}))

(defn- command
  "Which go command `argv` is: \"list\", \"vet\", \"test -n\" or \"test -c\"."
  [[_ a _ b c]]
  (if (= "-C" a) (str b " " c) a))

(def ^:private vet-line
  "TERM='dumb' /go/pkg/tool/linux_amd64/vet -atomic -printf -slog $WORK/b001/vet.cfg\n")

(deftest the-whole-module-is-compiled-with-the-same-build
  (testing "the tags and the build flags, and no file is written"
    (let [{:keys [result err calls]}
          (compiling {:tags ["a" "b"]
                      :go-flags ["-short" "-race" "-ldflags" "-s -w" "-gcflags=all=-N" "-run=X" "-args" "-asan"]}
                     #(case (command %)
                        "list" {:err "go: downloading x\n"}
                        "test -n" {:err vet-line}
                        nil))
          build ["-tags" "a,b" "-race" "-ldflags" "-s -w" "-gcflags=all=-N"]]
      (is (= [{:ok? true :outcome :green} ""] [result err]))
      (is (= ["list" "test -n" "vet"] (map command calls)))
      (is (= (concat ["go" "list" "-buildvcs=false" "-export"] build ["-f" "{{\"\"}}" "./..." :dir "/repo"])
             (first calls)))
      (is (= (concat ["go" "vet" "-buildvcs=false"] build ["-atomic" "-printf" "-slog" "./..." :dir "/repo"])
             (last calls))
          "vet runs the checks that go test names")))
  (testing "a package that does not compile is named, after what go says, and vet is not asked"
    (let [said "# m/cmd/app\ncmd/app/main.go:3:15: declared and not used: x\n"
          {:keys [result err calls]} (compiling {:tags [] :go-flags []} (constantly {:exit 1 :out "\n\n" :err said}))]
      (is (= [{:ok? false :outcome :failed} (str said "murmuration: the module does not compile: m/cmd/app\n")]
             [result err]))
      (is (= ["list"] (map command calls)))))
  (testing "go that cannot be started is no green build"
    (is (false? (:ok? (:result (compiling {:tags [] :go-flags []}
                                          (fn [_] (throw (java.io.IOException. "no go"))))))))))

(deftest the-vet-checks-are-those-of-go-test
  (let [run (fn [go-flags answers]
              (let [r (compiling {:tags ["a"] :go-flags go-flags} #(get answers (command %)))]
                (assoc r :commands (map command (:calls r)))))
        finding {:exit 1 :err "x/x.go:3:1: bad\n"}]
    (testing "-vet of the go flags is asked with, in both spellings"
      (doseq [flags [["-vet=printf"] ["-vet" "printf"]]]
        (is (= flags (filter (set flags) (second (:calls (run flags {"test -n" {:err vet-line}}))))))))
    (testing "-vet=off, the last one counts"
      (doseq [flags [["-vet=off"] ["--vet" "off"] ["-vet=printf" "-short" "-vet=off"]]]
        (is (= ["list"] (:commands (run flags {})))))
      (is (= ["list" "test -n" "vet"] (:commands (run ["-vet=off" "-vet=printf"] {"test -n" {:err vet-line}})))))
    (testing "all: go test names no check, and vet runs every one"
      (is (= ["go" "vet" "-buildvcs=false" "-tags" "a" "./..." :dir "/repo"]
             (last (:calls (run ["-vet=all"] {"test -n" {:err "/go/tool/vet $WORK/b001/vet.cfg\n"}}))))))
    (testing "the line of Windows"
      (is (= ["-atomic" "-tests" "./..."]
             (->> (run [] {"test -n" {:err "\"C:\\\\go\\\\tool\\\\vet.exe\" -atomic -tests \"$WORK\\\\b001\\\\vet.cfg\"\r\n"}})
                  :calls last (drop 5) (take 3)))))
    (testing "a finding makes the module red"
      (let [{:keys [result err]} (run [] {"test -n" {:err vet-line} "vet" finding})]
        (is (= {:ok? false :outcome :failed} result))
        (is (= "x/x.go:3:1: bad\nmurmuration: the vet checks that go test runs do not pass\n" err))))
    (testing "a go whose list cannot be read: go test itself vets, and runs no test"
      (doseq [unread [{:err "vet, in words of another go\n"} {:exit 2 :err vet-line}]]
        (let [{:keys [commands calls]} (run ["-race" "-vet=printf" "-short"] {"test -n" unread})]
          (is (= ["list" "test -n" "test -c"] commands))
          (is (= ["-tags" "a" "-race" "-vet=printf" "./..."] (take-last 5 (last calls)))))
        (is (= {:ok? false :outcome :failed} (:result (run [] {"test -n" unread "test -c" finding}))))))))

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
