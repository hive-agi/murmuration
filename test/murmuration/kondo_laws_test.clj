(ns murmuration.kondo-laws-test
  "An exported clj-kondo config may be wrong in any way and still hides no
  dependency: with it, only the \"*\" of a name it explains goes."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [murmuration.adapter.clojure :as clj]
            [murmuration.adapter.kondo-exports :as exports]
            [murmuration.graph :as graph]
            [murmuration.kondo-exports-test :as base]
            [murmuration.run :as run]))

(def hooks
  "Hooks that are wrong, each in its own way, and one that is right."
  "(ns hooks.wrong (:require [clj-kondo.hooks-api :as api]))
(defn- form [& nodes] {:node (api/list-node nodes)})
(defn- sym [s] (api/token-node s))
(defn- names [node]
  (filter #(and (api/token-node? %) (symbol? (api/sexpr %)))
          (tree-seq :children :children (api/vector-node (rest (:children node))))))
(defn drops [_] {:node (sym nil)})
(defn throws [_] (throw (ex-info \"no luck\" {})))
(defn others [{:keys [node]}]
  (apply form (sym 'do) (map #(with-meta (sym 'clojure.core/inc) (meta %)) (names node))))
(defn quotes [{:keys [node]}] (form (sym 'quote) (api/vector-node (names node))))
(defn defines [{:keys [node]}]
  (apply form (sym 'do) (map #(api/list-node [(sym 'def) % (sym nil)]) (names node))))
(defn finds [{:keys [node]}]
  (form (sym 'quote) (with-meta (sym 'other.place/thing) (meta node))))
(defn spaces [{:keys [node]}]
  {:node (with-meta (api/list-node [(sym 'ns) (sym 'phantom.space)])
           {:row 1 :col 1 :end-row 1000 :end-col 1})})
(defn endless-span [{:keys [node]}]
  {:node (with-meta (api/list-node [(sym 'def) (sym 'odd) (sym nil)]) {:row 1 :col 1})})
(defn backward-span [{:keys [node]}]
  {:node (with-meta (api/list-node [(sym 'def) (sym 'odd) (sym nil)])
           {:row 3 :col 9 :end-row 1 :end-col 2})})
(defn half [{:keys [node]}]
  (let [[_ binding & body] (:children node)
        bound (first (:children binding))]
    (apply form (sym 'do) (api/list-node [(sym 'let) (api/vector-node [bound (sym nil)])]) bound body)))
(defn loops [_] (loop [] (recur)))
(defn holds-on [_] (try (loop [] (recur)) (catch Exception _ (loop [] (recur)))))
(defn right [{:keys [node]}]
  (let [[_ binding & body] (:children node)]
    (apply form (sym 'let) binding body)))\n")

(def home "clj-kondo.exports/lib/wrong/")

(defn- export
  "A classpath of one directory that exports `config` and the hooks above."
  [config]
  [(base/write! (base/temp-dir) {(str home "config.edn") (pr-str config)
                                 (str home "hooks/wrong.clj") hooks})])

(defn- hook [macro hook-name]
  {:hooks {:analyze-call {(symbol "lib.mac" (str macro)) (symbol "hooks.wrong" (str hook-name))}}})

(def core "(ns a.core)\n(defn price [x] (inc x))\n(defn rate [] 3)\n")

(defn- project
  "A project whose test a.x-test holds `form`."
  [form]
  {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]}}}"
   "src/a/core.clj" core
   "test/a/x_test.clj" (str "(ns a.x-test (:require [lib.mac :as m] [a.core :as c]))\n" form "\n")})

(def price ["src/a/core.clj" "(inc x)" "(+ 1 x)"])
(def rate ["src/a/core.clj" "3" "4"])

(defn- lines [said]
  (filter #(str/starts-with? % "murmuration:") (str/split-lines said)))

(deftest an-export-takes-only-the-star
  (doseq [[what form config]
          [["a local" "(m/using [price] (price 2))" '{:lint-as {lib.mac/using clojure.core/fn}}]
           ["a declaration" "(m/privates c price)" '{:lint-as {lib.mac/privates clojure.core/declare}}]
           ["another symbol at that place" "(m/using [price] (price 2))" (hook 'using 'others)]
           ["quoted names" "(m/using [price] (price 2))" (hook 'using 'quotes)]
           ["a definition for each name" "(m/using [price] (price 2))" (hook 'using 'defines)]]]
    (testing what
      (is (= #{"a.x-test"} (base/runs (project form) (export config) price)))))
  (testing "and the star does go"
    (is (= #{} (base/runs (project "(m/using [price] (price 2))")
                          (export '{:lint-as {lib.mac/using clojure.core/fn}}) rate))))
  (testing "but not for a name that the hook puts another one in place of"
    (is (= #{"a.x-test"} (base/runs (project "(m/using [price] (price 2))")
                                    (export (hook 'using 'others)) rate)))))

(deftest an-export-does-not-make-a-lookup-certain
  (testing "a lookup by a computed name, for which a hook gives a quoted symbol"
    (is (= #{"a.x-test"}
           (base/runs (project "(defn t [] (resolve (m/name-of (str \"a.\" \"core\") \"price\")))")
                      (export (hook 'name-of 'finds)) price))))
  (testing "a path in the text, over which a hook lays an ns form"
    (is (= #{"a.x-test"}
           (base/runs (project "(defn t [] (m/files \"src/a\"))\n(m/top)")
                      (export (hook 'top 'spaces)) price)))))

(deftest a-hook-with-odd-positions-does-not-stop-the-plan
  (doseq [odd '[endless-span backward-span spaces]]
    (testing odd
      (let [{:keys [plan runs]} (base/planned (project "(defn before [] 1)\n(m/odd n (c/price 1))")
                                              (export (hook 'odd odd)) price)]
        (is (= #{"a.x-test"} runs))
        (is (nil? (:all? plan)))
        (is (= [] (:skip plan)))))))

(deftest a-graph-that-cannot-be-made-with-exports-is-made-without
  (with-redefs [exports/explain (fn [plain _]
                                  {:findings [] :names #{}
                                   :analysis {:var-usages (map #(assoc % :row "one")
                                                               (get-in plain [:analysis :var-usages]))}})]
    (let [{:keys [runs err]} (base/planned (project "(defn before [] 1)\n(m/defgen n 1)")
                                           (export '{:lint-as {lib.mac/defgen clojure.core/def}}) rate)]
      (is (= #{"a.x-test"} runs))
      (is (= 1 (count (lines err)))))))

(deftest a-hook-that-does-not-end-is-left-behind
  (doseq [endless '[loops holds-on]]
    (testing endless
      (let [waits (atom 0)]
        (with-redefs [exports/limit-ms (fn [_] (swap! waits inc) 1500)]
          (let [{:keys [runs err]} (base/planned (project "(m/defgen n 1)")
                                                 (export (hook 'defgen endless)) rate)]
            (is (= #{"a.x-test"} runs))
            (is (= 1 (count (lines err))))
            (is (str/includes? err "did not end"))
            (is (= 1 @waits) "the second state does not wait again"))))))
  (testing "it does not go on working"
    (Thread/sleep 500)
    (is (= #{} (into #{} (comp (filter #(= "murmuration-kondo-exports" (.getName ^Thread %)))
                               (map #(.getState ^Thread %))
                               (filter #{Thread$State/RUNNABLE}))
                     (keys (Thread/getAllStackTraces))))))
  (testing "the next plan uses its exports"
    (is (= #{} (base/runs (project "(m/with-it [y 1] (inc y))") (export (hook 'with-it 'right)) rate)))))

(deftest a-name-that-the-exports-leave-unresolved-stays-uncertain
  (is (= #{"a.x-test"}
         (base/runs (project "(m/with-it [y 1] (inc y))") (export (hook 'with-it 'half)) rate))))

(deftest a-name-that-stands-for-code-elsewhere-stays-uncertain
  (let [files (fn [definition implementation call]
                (assoc (project call)
                       "src/a/port.clj" (str "(ns a.port (:require [lib.mac :as m]))\n" definition "\n")
                       "src/a/impl.clj" (str "(ns a.impl (:require [a.port :as p]))\n" implementation "\n")
                       "test/a/x_test.clj" (str "(ns a.x-test (:require [a.port :as p]))\n" call "\n")))
        impl ["src/a/impl.clj" "41" "42"]]
    (doseq [target '[clojure.core/defprotocol clojure.core/def clj-kondo.lint-as/def-catch-all]]
      (testing (str "a protocol read as " target)
        (is (= #{"a.x-test"}
               (base/runs (files "(m/defport P (answer [_]))"
                                 "(extend-type String p/P (answer [_] 41))"
                                 "(defn t [] (p/answer \"\"))")
                          (export {:lint-as {'lib.mac/defport target}}) impl)))))
    (testing "a protocol with an implementation that no analysis sees"
      (is (= #{"a.x-test"}
             (base/runs (files "(m/defport P (answer [_]))"
                               "(extend String p/P {:answer (fn [_] 41)})"
                               "(defn t [] (p/answer \"\"))")
                        (export '{:lint-as {lib.mac/defport clojure.core/defprotocol}}) impl))))
    (doseq [target '[clojure.core/defmulti clojure.core/def]]
      (testing (str "a multimethod read as " target)
        (is (= #{"a.x-test"}
               (base/runs (files "(m/defopen answer identity)"
                                 "(defmethod p/answer 1 [_] 41)"
                                 "(defn t [] (p/answer 1))")
                          (export {:lint-as {'lib.mac/defopen target}}) impl)))))))

(deftest the-project-wins-however-it-names-a-macro
  (let [cp [(base/jar! (base/export base/good))]
        with-config (fn [config]
                      (assoc base/project
                             ".clj-kondo/config.edn" (pr-str config)
                             ".clj-kondo/hooks/own.clj"
                             "(ns hooks.own (:require [clj-kondo.hooks-api :as api]))
(defn plain [{:keys [node]}] {:node (api/list-node (cons (api/token-node 'do) (rest (:children node))))})\n"))]
    (doseq [[what test-name config]
            [["a group of namespaces" "a.def-test"
              '{:ns-groups [{:pattern "lib[.].*" :name libs}]
                :hooks {:analyze-call {libs/defgen hooks.own/plain}}}]
             ["a group of files" "a.def-test"
              '{:ns-groups [{:filename-pattern ".*def_test.*" :name libs}]
                :hooks {:analyze-call {libs/defgen hooks.own/plain}}}]
             ["over a hook, for one namespace" "a.let-test"
              '{:config-in-ns {a.let-test {:lint-as {lib.mac/with-it clojure.core/comment}}}}]
             ["over a hook, inside a call" "a.let-test"
              '{:config-in-call {clojure.test/deftest {:lint-as {lib.mac/with-it clojure.core/comment}}}}]]]
      (testing what
        (is (contains? (base/runs (with-config config) cp :elsewhere) test-name))))
    (testing "a group that does not hold the macro leaves it to the exports"
      (is (= #{"a.other-test"}
             (base/runs (with-config '{:ns-groups [{:pattern "^other" :name libs}]
                                       :hooks {:analyze-call {libs/defgen hooks.own/plain}}})
                        cp :elsewhere))))))

(deftest every-form-of-an-export-is-read
  (testing "a :macroexpand hook"
    (is (= #{"a.other-test"}
           (base/runs base/project
                      [(base/write! (base/temp-dir)
                                    {(str home "config.edn")
                                     (pr-str '{:lint-as {lib.mac/defgen clojure.test/deftest}
                                               :hooks {:macroexpand {lib.mac/with-it hooks.expand/with-it}}})
                                     (str home "hooks/expand.clj")
                                     "(ns hooks.expand)\n(defmacro with-it [binding & body] `(let ~binding ~@body))\n"})]
                      :elsewhere))))
  (testing "a config directly below a name"
    (is (= #{"a.other-test"}
           (base/runs base/project
                      [(base/jar! (update-keys (base/export base/good) #(str/replace % "lib/mac/" "mac/")))]
                      :elsewhere))))
  (testing "nothing else of it is kept"
    (is (= #{:lint-as :analyze-call :macroexpand :classpath :broken :given-up}
           (set (keys (exports/from-classpath
                       (export '{:linters {:unresolved-symbol {:level :off}} :skip-args [a/b]
                                 :config-in-ns {a.x-test {:ignore true}}})
                       (base/temp-dir))))))))

(deftest a-changed-hook-comes-with-changed-code
  (let [files (merge (project "(m/using [] 1)")
                     {"deps.edn" "{:paths [\"src\" \"resources\"] :aliases {:test {:extra-paths [\"test\"]}}}"
                      (str "resources/" home "config.edn")
                      (pr-str '{:hooks {:analyze-call {lib.mac/using hooks.mine/using}}})
                      (str "resources/" home "hooks/mine.clj")
                      "(ns hooks.mine (:require [clj-kondo.hooks-api :as api]))
(defn using [_] {:node (api/list-node [(api/token-node 'a.core/price) (api/token-node 1)])})\n"})
        {:keys [root]} (base/planned files [] nil)
        plan #(run/plan {:root root :since "HEAD" :classpath [(str (io/file root "resources"))]})]
    (base/write! root {"src/a/core.clj" (str/replace core "(inc x)" "(+ 1 x)")})
    (is (= '[a.x-test] (map :ns (:run (plan)))) "the hook as committed finds the edge")
    (base/write! root {(str "resources/" home "hooks/mine.clj")
                       "(ns hooks.mine (:require [clj-kondo.hooks-api :as api]))
(defn using [_] {:node (api/token-node nil)})\n"})
    (is (= '[a.x-test] (map :ns (:run (plan)))) "the hook as it is now does not")
    (is (some? (:all? (plan))))))

;; ---------------------------------------------------------------- the law

(def functions '[f0 f1 f2])
(def macros '[m0 m1 m2])

(def readings
  "What an export may say about a macro."
  (concat (for [target '[clojure.test/deftest clojure.core/def clojure.core/let clojure.core/fn
                         clojure.core/declare clojure.core/comment clojure.core/-> clojure.core/defn
                         clojure.core/defprotocol clojure.core/defmulti clojure.core/ns
                         clj-kondo.lint-as/def-catch-all]]
            [:lint-as target])
          (for [h '[drops throws others quotes defines finds spaces endless-span backward-span half right]]
            [:hook (symbol "hooks.wrong" (str h))])))

(def forms
  "Forms that run the function F, each by a name that stands in the text or by
  one that no text has."
  {:defines "(m/M made (c/F 1))"
   :binds "(m/M [y (c/F 1)] (inc y))"
   :inside "(defn t [] (m/M [y (c/F 1)] (inc y)))"
   :bare "(m/M [F] (F 2))"
   :listed "(m/M c F)"
   :looked-up "(defn t [] (resolve (m/M (str \"a.\" \"core\") (str \"F\"))))"
   :read "(defn t [] (m/M \"src/a\"))"
   :through "(defn t [] (mid/made))"})

(def gen-case
  (gen/hash-map
   :says (apply gen/hash-map (mapcat #(vector % (gen/elements readings)) macros))
   :mid (gen/tuple (gen/elements macros) (gen/elements functions))
   :tests (gen/vector (gen/tuple (gen/elements (sort (keys forms))) (gen/elements macros)
                                 (gen/elements functions))
                      1 4)))

(defn- filled [text macro function]
  (-> text (str/replace "M" (str macro)) (str/replace "F" (str function))))

(defn- files-of [{:keys [mid tests]}]
  (into {"src/a/core.clj" (apply str "(ns a.core)\n" (for [f functions] (str "(defn " f " [x] x)\n")))
         "src/a/mid.clj" (str "(ns a.mid (:require [lib.mac :as m] [a.core :as c]))\n"
                              (filled (:defines forms) (first mid) (second mid)) "\n")}
        (map-indexed (fn [i [kind macro function]]
                       [(str "test/a/t" i "_test.clj")
                        (str "(ns a.t" i "-test (:require [lib.mac :as m] [a.core :as c] [a.mid :as mid]))\n"
                             (filled (forms kind) macro function) "\n")]))
        tests))

(defn- config-of [{:keys [says]}]
  (reduce-kv (fn [config macro [kind target]]
               (assoc-in config (if (= :hook kind) [:hooks :analyze-call] [:lint-as])
                         (assoc (get-in config (if (= :hook kind) [:hooks :analyze-call] [:lint-as]) {})
                                (symbol "lib.mac" (str macro)) target)))
             {} says))

(defn- selected [g function]
  (get-in (graph/select g {:rev 1 :deltas [{:id (clj/definition-id "a.core" function)}]} (:tests g))
          [:value :selected]))

(defn- star? [edge] (= "*" (:to edge)))

(defn- broken-laws
  "The laws that the graphs without and with the export of a case do not keep."
  [{:keys [mid tests] :as case}]
  (let [root (base/write! (base/temp-dir) (files-of case))
        graph-of (fn [found]
                   (clj/analyze {:root root :paths ["src"] :test-paths ["test"]
                                 :exports found :say (constantly nil)}))
        off (graph-of nil)
        on (graph-of (exports/from-classpath (export (config-of case)) (base/temp-dir)))
        real (reduce (fn [m [i [kind _ function]]]
                       (update m (if (= :through kind) (second mid) function) (fnil conj #{})
                               (clj/test-id (str "a.t" i "-test"))))
                     {} (map-indexed vector tests))
        certain #(update % :edges (partial remove star?))]
    (cond-> []
      (not= (:subjects off) (:subjects on)) (conj :same-subjects)
      (not= (:unresolved off) (:unresolved on)) (conj :same-unread-files)
      (not (set/subset? (set (remove star? (:edges off))) (set (:edges on)))) (conj :no-edge-lost)
      (not-every? (fn [f] (set/subset? (selected (certain off) f) (selected on f))) functions)
      (conj :nothing-lost-but-by-the-star)
      (not-every? (fn [[f needed]] (set/subset? needed (selected on f))) real)
      (conj :real-dependencies-selected))))

(deftest no-export-loses-a-test-that-depends-on-the-change
  (let [result (tc/quick-check 120 (prop/for-all [case gen-case] (= [] (broken-laws case))))
        found (get-in result [:shrunk :smallest 0])]
    (is (:pass? result) (pr-str (:seed result) found (when found (broken-laws found))))))
