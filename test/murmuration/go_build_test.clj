(ns murmuration.go-build-test
  "The command lines that compile the module and of a long go test, with the
  shell stood in."
  (:require [cheshire.core :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.go-env :as go-env]
            [murmuration.adapter.go-project :as go]
            [murmuration.go-shop :as shop]))

(defn- compiling
  "Compile the module /repo with `settings`, each go command answered by
  `answer`, a function of its arguments: {:result :err :calls :options}, the
  calls without their options, which are :dir and, for a call that gets its own,
  :goflags. GOFLAGS is empty unless `answer` says otherwise."
  [settings answer]
  (let [calls (atom [])
        err (java.io.StringWriter.)
        called (fn [argv options]
                 (swap! calls conj [(vec argv) options])
                 (merge {:exit 0 :err "" :out (if (= "env" (second argv)) "{\"GOFLAGS\": \"\"}\n" "")}
                        (answer (vec argv))))
        result (with-redefs [shell/sh (fn [& args]
                                        (let [[argv options] (split-with string? args)]
                                          (called argv (apply hash-map options))))
                             go-env/sh-with (fn [goflags root argv]
                                              (called argv {:dir root :goflags goflags}))]
                 (binding [*err* err]
                   ((:compile go/adapter) {:root "/repo" :settings settings})))]
    {:result result :err (str err) :calls (map first @calls) :options (map second @calls)}))

(defn- command
  "Which go command `argv` is: \"list\", \"env\", \"vet\", \"test -n\" or \"test -c\"."
  [[_ a b]]
  (if (= "test" a) (str a " " b) a))

(def ^:private vet-line
  "TERM='dumb' /go/pkg/tool/linux_amd64/vet -atomic -printf -slog $WORK/b001/vet.cfg\n")

(deftest the-whole-module-is-compiled-with-the-same-build
  (testing "the tags and the build flags, and no file is written"
    (let [{:keys [result err calls options]}
          (compiling {:tags ["a" "b"]
                      :go-flags ["-short" "-race" "-ldflags" "-s -w" "-gcflags=all=-N" "-run=X" "-args" "-asan"]}
                     #(case (command %)
                        "list" {:err "go: downloading x\n"}
                        "test -n" {:err vet-line}
                        nil))
          build ["-tags" "a,b" "-race" "-ldflags" "-s -w" "-gcflags=all=-N"]]
      (is (= [{:ok? true :outcome :green} ""] [result err]))
      (is (= ["list" "env" "test -n" "vet"] (map command calls)))
      (is (= #{"/repo"} (set (map :dir options))) "each in the module, whose go.mod may choose the go")
      (is (= (concat ["go" "list" "-buildvcs=false" "-export"] build ["-f" "{{\"\"}}" "./..."])
             (first calls)))
      (is (= (concat ["go" "vet" "-buildvcs=false"] build ["-atomic" "-printf" "-slog" "./..."])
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
        asked (fn [r] (first (filter #(= "test -n" (command %)) (:calls r))))
        finding {:exit 1 :err "x/x.go:3:1: bad\n"}]
    (testing "-vet of the go flags is asked with, in both spellings"
      (doseq [flags [["-vet=printf"] ["-vet" "printf"]]]
        (is (= flags (filter (set flags) (asked (run flags {"test -n" {:err vet-line}})))))))
    (testing "-vet=off, the last one counts"
      (doseq [flags [["-vet=off"] ["--vet" "off"] ["-vet=printf" "-short" "-vet=off"]]]
        (is (= ["list" "env"] (:commands (run flags {})))))
      (is (= ["list" "env" "test -n" "vet"] (:commands (run ["-vet=off" "-vet=printf"] {"test -n" {:err vet-line}})))))
    (testing "all: go test names no check, and vet runs every one"
      (is (= ["go" "vet" "-buildvcs=false" "-tags" "a" "./..."]
             (last (:calls (run ["-vet=all"] {"test -n" {:err "/go/tool/vet $WORK/b001/vet.cfg\n"}}))))))
    (testing "the line of Windows"
      (is (= ["-atomic" "-tests" "./..."]
             (->> (run [] {"test -n" {:err "\"C:\\\\go\\\\tool\\\\vet.exe\" -atomic -tests \"$WORK\\\\b001\\\\vet.cfg\"\r\n"}})
                  :calls last (drop 5)))))
    (testing "the last line: those before it are for packages of the standard library"
      (is (= ["-atomic" "-printf" "-slog" "./..."]
             (->> (run [] {"test -n" {:err (str "/go/tool/vet -unsafeptr=false $WORK/b007/vet.cfg\n" vet-line)}})
                  :calls last (drop 5)))))
    (testing "the file that the question needs is deleted"
      (let [there? (atom nil)
            r (compiling {:tags [] :go-flags []}
                         (fn [argv] (when (= "test -n" (command argv))
                                      (reset! there? (.exists (java.io.File. ^String (last argv))))
                                      {:err vet-line})))]
        (is (true? @there?))
        (is (not (.exists (java.io.File. (str (last (asked r)))))))))
    (testing "a finding makes the module red"
      (let [{:keys [result err]} (run [] {"test -n" {:err vet-line} "vet" finding})]
        (is (= {:ok? false :outcome :failed} result))
        (is (= "x/x.go:3:1: bad\nmurmuration: the vet checks that go test runs do not pass\n" err))))
    (testing "something that vet needs is missing"
      (let [{:keys [result err]} (run [] {"test -n" {:err vet-line}
                                          "vet" {:exit 1 :err "go: example.invalid/x@v1.0.0: module lookup disabled by GOPROXY=off\n"}})]
        (is (= {:ok? false :outcome :not-run} result))
        (is (str/includes? err "murmuration: go vet could not check the module, a dependency of the project is missing"))))
    (testing "GOFLAGS cannot be read"
      (doseq [answer [{:exit 1 :err "go: no\n"} {:out "-tags=y\n"} {:out "{}"} {:out ""}]]
        (let [{:keys [result commands err]} (run [] {"env" answer})]
          (is (= [{:ok? false :outcome :failed} ["list" "env"]] [result commands]))
          (is (str/includes? err "murmuration: go env GOFLAGS failed, so the vet checks did not run")))))
    (testing "a go whose list cannot be read: go test itself vets, and runs no test"
      (doseq [unread [{:err "vet, in words of another go\n"} {:exit 2 :err vet-line}]]
        (let [{:keys [commands calls]} (run ["-race" "-vet=printf" "-short"] {"test -n" unread})]
          (is (= ["list" "env" "test -n" "test -c"] commands))
          (is (= ["-tags" "a" "-race" "-vet=printf" "./..."] (take-last 5 (last calls)))))
        (is (= {:ok? false :outcome :failed} (:result (run [] {"test -n" unread "test -c" finding}))))))
    (testing "and which cannot do that for several packages"
      (let [{:keys [result err]} (run [] {"test -c" {:exit 1 :err "cannot use -c flag with multiple packages\n"}})]
        (is (= {:ok? false :outcome :not-run} result))
        (is (str/includes? err "a program does not fit: go is older than the go 1.21"))))))

(deftest the-vet-step-gets-the-build-flags-of-goflags-only
  (let [run (fn [go-flags goflags & [unread?]]
              (let [r (compiling {:tags [] :go-flags go-flags}
                                 #(case (command %)
                                    "env" {:out (json/generate-string {:GOFLAGS goflags})}
                                    "test -n" {:err (if unread? "" vet-line)}
                                    nil))
                    by-command (zipmap (map command (:calls r)) (map vector (:calls r) (:options r)))]
                (assoc r :by by-command :commands (map command (:calls r)))))
        given (fn [r nm] (get-in r [:by nm 1 :goflags]))]
    (testing "build flags stay as they are written, quotes too"
      (doseq [flags ["-tags=a,b -mod=mod --race -trimpath -compiler=gc -buildvcs=false"
                     "'-gcflags=all=-N -l' \"-ldflags=-X 'm.V=1'\" -modfile=x.mod -overlay=o.json"]
              nm ["test -n" "vet"]]
        (is (= flags (given (run [] (str flags " -fix")) nm)))
        (is (= {:dir "/repo"} (get-in (run [] flags) [:by nm 1])) "nothing to take out: the environment as it is")))
    (testing "flags that write files, change the source or choose another checker go"
      (doseq [flag ["-coverprofile=c.out" "-vettool=/bin/false" "-fix" "--fix=true" "-diff" "-json" "-o=x" "-exec=x"
                    "-cpuprofile=c" "-n" "-c=1" "'-coverprofile=a b.out'" "-covermode=atomic" "-changed"]]
        (let [r (run [] (str "-tags=a " flag " -race"))]
          (is (= "-tags=a -race" (given r "test -n") (given r "vet")) flag))
        (is (= "-tags=a" (given (run [] (str flag " -tags=a") :unread) "test -c")) flag)))
    (testing "none left: a blank, since go reads an empty one from its settings file"
      (is (= " " (given (run [] "-fix") "vet"))))
    (testing "only the vet step gets it"
      (is (= {:dir "/repo"} (get-in (run [] "-fix") [:by "list" 1]))))
    (testing "-vet in GOFLAGS counts, below that of the go flags"
      (is (= ["list" "env"] (:commands (run [] "-race --vet=off"))))
      (is (= ["list" "env"] (:commands (run ["-vet=off"] "-vet=printf"))))
      (let [asked #(get-in % [:by "test -n" 0])]
        (is (some #{"-vet=printf"} (asked (run [] "-vet=off '-vet=printf'"))))
        (is (= ["-vet=slog"] (filter #(str/starts-with? % "-vet") (asked (run ["-vet=slog"] "-vet=off")))))))
    (testing "the question itself is not changed by GOFLAGS, nor changes the settings of go"
      (is (= ["go" "env" "-json=true" "-u=false" "-w=false" "GOFLAGS"] (get-in (run [] "") [:by "env" 0]))))))

(deftest the-tags-of-goflags-stay-beside-that-of-race
  (let [tags (fn [settings]
               (let [seen (atom nil)]
                 (with-redefs [shell/sh (fn [& args]
                                          (if (= "go" (first args))
                                            {:exit 0 :err ""
                                             :out (if (some #{"-json=true"} args)
                                                    (json/generate-string {:GOFLAGS "'-tags=integration,db' -changed"})
                                                    "GOFLAGS=''-tags=integration,db' -changed'\n")}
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
