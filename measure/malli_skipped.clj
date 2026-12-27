(ns malli-skipped
  "Skipped share before and after malli function schemas are interface text.
    clojure -M:test -m malli-skipped <project-root> <before|after>
  The same measurement runs on a before checkout and an after checkout, so it
  uses only the public API common to both (clj/analyze). `before`: a schema
  change moves the module that holds the form (or the definition for
  :malli/schema metadata). `after`: a schema change moves the definition's
  interface. An (m/=> var schema) form is counted when an malli.core/=>
  usage has a project definition as its first argument symbol. The script
  reads the schema targets itself from the analysis."
  (:require [clj-kondo.core :as kondo]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.clojure :as clj]
            [murmuration.edges :as edges]
            [murmuration.graph :as graph]))

(defn- source-files [root paths]
  (for [p paths
        ^java.io.File f (file-seq (io/file root p))
        :when (and (.isFile f)
                   (or (str/ends-with? (.getName f) ".clj")
                       (str/ends-with? (.getName f) ".cljc")
                       (str/ends-with? (.getName f) ".cljs"))
                   (not (str/includes? (str f) "/.clj-kondo/")))]
    (.getCanonicalPath f)))

(defn- analysis+texts [root paths test-paths]
  (let [root-f (.getCanonicalFile (io/file root))
        files (source-files root-f (concat paths test-paths))
        {:keys [analysis]} (kondo/run! {:lint files
                                        :config-dir (str (io/file root ".clj-kondo"))
                                        :cache false
                                        :config {:output {:canonical-paths true
                                                          :analysis {:var-definitions {:meta true}
                                                                     :var-usages true
                                                                     :namespace-definitions true
                                                                     :namespace-usages true
                                                                     :protocol-impls true
                                                                     :java-class-usages true
                                                                     :symbols true}}}})
        rel (fn [f] (str (.relativize (.toPath root-f) (.toPath (io/file f)))))
        rename (fn [m] (cond-> m (:filename m) (update :filename rel)))]
    {:analysis (update-vals analysis #(map rename %))
     :texts (into {} (map (fn [f] [(rel f) (slurp f)]) files))}))

(defn- offsets [^String text]
  (loop [i 0 acc [0]]
    (let [n (.indexOf text "\n" (int i))]
      (if (neg? n) acc (recur (inc n) (conj acc (inc n)))))))

(defn- offset [line-offsets text [row col]]
  (min (count text)
       (+ (get line-offsets (dec row) (count text)) (dec col))))

(defn- span-text [line-offsets text {:keys [row col end-row end-col]}]
  (subs text
        (offset line-offsets text [row col])
        (offset line-offsets text [end-row end-col])))

(defn- read-form [text]
  (try
    (binding [*read-eval* false]
      (let [r (java.io.PushbackReader. (java.io.StringReader. text))
            opts {:eof nil :read-cond :allow :features #{:clj}}
            f (read opts r)
            more (read opts r)]
        (when (and (some? f) (nil? more)) f)))
    (catch Throwable _ nil)))

(defn- arrow-targets
  "[ns name] of every project definition named by an (m/=> target schema)."
  [{:keys [analysis texts]}]
  (let [defs (set (for [d (:var-definitions analysis)]
                    [(:ns d) (symbol (str (:name d)))]))
        aliases (reduce (fn [m u]
                          (if (:alias u) (assoc-in m [(:filename u) (:alias u)] (:to u)) m))
                        {} (:namespace-usages analysis))
        offsets-by-file (into {} (map (fn [[f t]] [f (offsets t)]) texts))]
    (into #{}
          (keep (fn [u]
                  (when (and (= 'malli.core (:to u)) (= '=> (:name u)))
                    (let [text (get texts (:filename u))
                          ft (when (and text (contains? offsets-by-file (:filename u)))
                               (span-text (get offsets-by-file (:filename u)) text u))
                          form (when ft (read-form ft))]
                      (when (and (seq? form) (= 3 (count form))
                                 (= "=>" (some-> (first form) name))
                                 (symbol? (second form)))
                        (let [s (second form)
                              n (namespace s)
                              ns-sym (if n
                                       (get (get aliases (:filename u) {}) (symbol n) (symbol n))
                                       (symbol (str (:from u))))
                              target [ns-sym (symbol (name s))]]
                          (when (contains? defs target) target)))))))
          (:var-usages analysis))))

(defn- meta-targets [{:keys [analysis]}]
  (into #{}
        (for [d (:var-definitions analysis)
              :let [m (:meta d)]
              :when (and (map? m) (contains? m :malli/schema))]
          [(:ns d) (symbol (str (:name d)))])))

(defn- selected [g test-ids delta]
  (count (get-in (graph/select g {:rev 1 :deltas [delta]} test-ids) [:value :selected])))

(defn- delta [kind id]
  (if (= kind :interface)
    {:id id :old-interface "a" :new-interface "b"}
    {:id id :old-body "a" :new-body "b"}))

(defn- test-modules [g]
  (set (map :module (filter #(= :test (:kind %)) (:subjects g)))))

(defn- body-ids [g]
  (let [tests (test-modules g)]
    (for [s (:subjects g)
          :when (and (= :definition (:kind s)) (not (contains? tests (:module s))))]
      (:id s))))

(defn measure [root side]
  (let [paths ["src"] test-paths ["test"]
        g (clj/analyze {:root root :paths paths :test-paths test-paths})
        test-ids (edges/test-ids g)
        n-tests (count test-ids)
        at (analysis+texts root paths test-paths)
        arrows (arrow-targets at)
        metas (meta-targets at)
        def-id (fn [[n v]] (clj/definition-id (str n) (str v)))
        mod-id (fn [[n _]] (clj/module-id (str n)))
        rows (mapv (fn [target]
                     (let [id (def-id target)
                           arrow? (contains? arrows target)
                           meta? (contains? metas target)
                           [bkind bid] (if (= side :before)
                                         (if arrow?
                                           [:body (mod-id target)]
                                           [:body id])
                                         [:interface id])]
                       {:target target :arrow? arrow? :meta? meta?
                        :selected (selected g test-ids (delta bkind bid))}))
                   (sort-by str (into arrows metas)))
        defs (body-ids g)
        body-skipped (reduce + (map #(- n-tests (selected g test-ids (delta :body %))) defs))
        n-rows (count rows)
        skipped (reduce + (map #(- n-tests (:selected %)) rows))
        denom (* n-rows n-tests)]
    {:root root :side side :tests n-tests
     :schema-defs n-rows :arrow-defs (count (filter :arrow? rows)) :meta-defs (count (filter :meta? rows))
     :schema-skipped skipped :schema-denom denom
     :schema-share (if (pos? denom) (double (/ skipped denom)) 0.0)
     :body-defs (count defs) :body-skipped body-skipped
     :body-denom (* (count defs) n-tests)
     :body-share (if (pos? (* (count defs) n-tests))
                   (double (/ body-skipped (* (count defs) n-tests))) 0.0)
     :rows rows}))

(defn -main [root side]
  (let [r (measure root (keyword side))]
    (println (pr-str (dissoc r :rows)))
    (doseq [row (take 20 (:rows r))] (println "  " (pr-str row)))
    (shutdown-agents)))
