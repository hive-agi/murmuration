(ns murmuration.adapter.clojure
  "clj-kondo analysis into the neutral graph. All knowledge of Clojure is here.

  Subjects
    \"clojure:<ns>\"          the module: the text of its files outside every
                            definition (ns form, defmethod, extend, comments)
    \"clojure:<ns>/<name>\"   a definition: its text, position not included
    \"test:clojure:<ns>\"     a test namespace, the unit that is selected

  Edges, all :on :body. The owner of a usage is the innermost definition around
  its position, or the module when there is none; no usage is dropped for want
  of an owner.
    owner -> used definition            :uses (macros included: a macro's own
                                        body names what its expansion uses)
    definition -> its module            :requires (loading the module)
    module -> required module           :requires
    test -> its module, definitions     :uses
    protocol, method <-> implementer    :implements
    multimethod <-> owner of a method   :implements
    owner -> quoted or named symbol     :names-at-run-time
    owner -> \"*\"                        :names-at-run-time, for a lookup by a
                                        name that is not literal, for code
                                        that reads files, and for a name
                                        clj-kondo cannot resolve (an inline
                                        ignore, ns metadata or a call's
                                        config cannot hide it)

  `->graph` is pure. `analyze` runs clj-kondo and reads the files."
  (:require [clj-kondo.core :as kondo]
            [clj-kondo.impl.config :as kondo-config]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.dialect :as dialect]
            [murmuration.edges :as edges]
            [murmuration.subject :as subject]
            [murmuration.adapter.branches :as branches]
            [murmuration.adapter.malli :as malli]
            [murmuration.adapter.kondo-exports :as exports])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util StringTokenizer)))

(def lang "clojure")

(defn module-id [ns-name] (subject/id lang (str ns-name)))
(defn definition-id [ns-name var-name] (subject/id lang (str ns-name) (str var-name)))
(defn test-id [ns-name] (str "test:" (module-id ns-name)))

(def lookup-vars
  "Core functions that find a var or namespace by a name given at run time."
  '#{resolve requiring-resolve ns-resolve find-var intern the-ns find-ns})

(def open-vars
  "Core functions whose reach no name in the source can bound."
  '#{eval load load-file load-string load-reader all-ns ns-publics ns-interns ns-map
     read-string read loaded-libs})

(def file-vars
  "Functions that read files: the files they read are not known."
  '#{clojure.core/slurp clojure.core/file-seq clojure.java.io/file
     clojure.java.io/reader clojure.java.io/resource clojure.java.io/input-stream})

(def default-dialect
  "What the analysis needs of a dialect, for a project that Clojure itself
  tests: a .cljc file is read for both platforms."
  {:syntax {".clj" [#{:clj}] ".cljc" [#{:clj} #{:cljs}] ".cljs" [#{:cljs}]}
   :names {}})

(defn- core? [ns-name] (contains? '#{clojure.core cljs.core} ns-name))

(defn- start [m] [(:row m) (:col m)])
(defn- end [m] [(:end-row m) (:end-col m)])
(defn- before-eq? [a b] (not (pos? (compare a b))))

(defn- within?
  "Is position `pos` inside the span of `m`, end not included?"
  [m pos]
  (and (before-eq? (start m) pos) (neg? (compare pos (end m)))))

(defn- innermost
  "The smallest span of `spans` that holds `pos`."
  [spans pos]
  (->> spans
       (filter #(within? % pos))
       (sort-by start)
       last))

;; ---------------------------------------------------------------- text

(defn- offsets
  "Offset of the first character of each line."
  [^String text]
  (loop [i 0 acc [0]]
    (let [n (.indexOf text "\n" (int i))]
      (if (neg? n) acc (recur (inc n) (conj acc (inc n)))))))

(defn- offset [line-offsets text [row col]]
  (min (count text)
       (+ (get line-offsets (dec row) (count text)) (dec col))))

(defn- cut
  "The text of a span."
  [line-offsets text m]
  (subs text
        (offset line-offsets text (start m))
        (offset line-offsets text (end m))))

(defn- outside
  "The text outside every span."
  [line-offsets text spans]
  (loop [pos 0
         spans (sort-by start spans)
         acc []]
    (if-let [s (first spans)]
      (let [from (offset line-offsets text (start s))
            to (offset line-offsets text (end s))]
        (if (< from pos)
          (recur (max pos to) (rest spans) acc)
          (recur to (rest spans) (conj acc (subs text pos from)))))
      ;; a piece ends where a definition does, so its outer space is never
      ;; inside a string: adding or moving a definition does not change it
      (str/join "\n" (remove str/blank? (map str/trim (conj acc (subs text pos))))))))

;; ---------------------------------------------------------------- graph

(defn- span-key [m] [(:filename m) (:row m) (:col m)])

(defn- owner-fn
  "A function from {:filename :row :col :from} to the id that owns the place."
  [definitions]
  (let [by-file (update-vals (group-by :filename definitions)
                             (fn [ds]
                               ;; several vars may share one span (a record and
                               ;; its constructors): the first one stands for it
                               (->> ds (group-by span-key) vals (map first))))]
    (fn [{:keys [filename from] :as m}]
      (if-let [d (innermost (by-file filename) (start m))]
        (definition-id (:ns d) (:name d))
        (module-id from)))))

(defn- sibling-edges
  "Vars made by one form depend on the first of them, both ways."
  [definitions]
  (for [[_ ds] (group-by span-key definitions)
        :let [[a & more] (distinct (map #(definition-id (:ns %) (:name %)) ds))]
        b more
        e [(edges/edge a b :uses) (edges/edge b a :uses)]]
    e))

(defn- symbols-in
  "Quoted symbols inside the span of a call."
  [symbols call]
  (filter #(within? call (start %)) symbols))

(defn- lookup-edges
  "Edges of a lookup by name. With a literal, qualified symbol in the call,
  `symbol-edges` draws the edge; without one the target is unknown."
  [owner symbols-by-file call]
  (when-not (some #(namespace (:symbol %))
                  (symbols-in (symbols-by-file (:filename call)) call))
    [(edges/unresolved-edge (owner call))]))

(defn- symbol-edges
  "A quoted, qualified symbol that names a definition or module of the project."
  [owner definition-ids modules sym]
  (let [s (:symbol sym)
        n (namespace s)
        target (cond
                 (nil? n) nil
                 (contains? definition-ids (definition-id n (name s))) (definition-id n (name s))
                 (contains? modules (symbol n)) (module-id n))]
    (when target [(edges/edge (owner sym) target :names-at-run-time)])))

(defn- line-words
  "[column word] for the words of a line; a qualified symbol is one word."
  [line]
  (loop [col 1
         tokens (enumeration-seq (StringTokenizer. line " \t\r,;()[]{}\"'`~@^#\\" true))
         acc []]
    (if-let [^String t (first tokens)]
      (recur (+ col (count t)) (rest tokens) (conj acc [col t]))
      acc)))

(defn- named-modules
  "Places outside the ns form where a text names a module of the project. The
  analysis reports no bare symbol, and a string can name a namespace too. A
  name of one segment counts only right after a quote: it may be any word."
  [modules filename text ns-forms]
  (for [[i line] (map-indexed vector (str/split-lines text))
        [[_ before] [col word]] (partition 2 1 (cons nil (line-words line)))
        :let [place {:filename filename :row (inc i) :col col}]
        :when (and (contains? modules (symbol word))
                   (or (str/includes? word ".") (= "'" before))
                   (not-any? #(within? % (start place)) ns-forms))]
    (assoc place :module (symbol word))))

(defn- quote-cols
  "Columns of the double-quote tokens on a line."
  [tokens]
  (for [[col word] tokens :when (= "\"" word)] col))

(defn- candidates
  "[index open-col content-col text] for the text between every two
  neighbouring double quotes of a line; a lone quote gives nothing."
  [line tokens]
  (let [qs (quote-cols tokens)]
    (for [[i [open close]] (map-indexed vector (partition 2 1 qs))
          :when (< open close)]
      [i open (inc open) (subs line open (dec close))])))

(defn- innermost-form
  "The innermost form still open before `col`, from the tokens of the line
  outside string literals (a double quote toggles the string state): its
  opening mark and its head, the token right after the mark. nil when no form
  is open."
  [tokens col]
  (loop [ts tokens in? false stack []]
    (if-let [[c w] (first ts)]
      (cond
        (>= c col) (peek stack)
        (= "\"" w) (recur (rest ts) (not in?) stack)
        in? (recur (rest ts) in? stack)
        (contains? #{"(" "[" "{"} w)
        (let [nxt (first (rest ts))
              head (when (and nxt (< (first nxt) col)
                              (not (contains? #{"(" "[" "{" ")" "]" "}"} (second nxt))))
                     (second nxt))]
          (recur (rest ts) in? (conj stack {:mark w :head head})))
        (contains? #{")" "]" "}"} w)
        (recur (rest ts) in? (if (seq stack) (pop stack) stack))
        :else (recur (rest ts) in? stack))
      (peek stack))))

(def ^:private string-functions
  "Names of the clojure.string functions whose string argument is surely an
  ordinary word, under the prefixes a project may write them with."
  (set (for [prefix ["str/" "string/" "clojure.string/"]
             n ["join" "split" "starts-with?" "ends-with?" "includes?"
                "index-of" "last-index-of" "blank?"]]
         (str prefix n))))

(defn- exempt-head?
  "=, not=, a function in `string-functions`, or str or format for a bare
  dot."
  [candidate head]
  (when head
    (or (contains? #{"=" "not="} head)
        (contains? string-functions head)
        (and (= "." candidate)
             (contains? #{"str" "format" "clojure.core/str" "clojure.core/format"}
                        head)))))

(defn named-paths
  "Places outside the ns form where a string literal names a path of the
  project: {:filename :row :col}, col at the first character of the text.
  A candidate is the text between two neighbouring double quotes of the line;
  it is left out as an ordinary word only when the line has an even number of
  quotes, no backslash, the candidate begins at an opening quote and is a
  direct argument of the innermost open round parenthesis whose head is =,
  not=, join, split, starts-with?, ends-with?, includes?, index-of,
  last-index-of or blank? of clojure.string, or str or format for a bare dot;
  otherwise it counts."
  [path? filename text ns-forms]
  (for [[i line] (map-indexed vector (str/split-lines text))
        :when (not (str/starts-with? (str/triml line) ";"))
        :let [tokens (line-words line)
              certain? (and (not (str/includes? line "\\"))
                            (even? (count (quote-cols tokens))))]
        [idx open content-col candidate] (candidates line tokens)
        :let [place {:filename filename :row (inc i) :col content-col}]
        :when (and (try (boolean (path? candidate)) (catch Exception _ false))
                   (not (and certain?
                             (even? idx)
                             (let [{:keys [mark head]} (innermost-form tokens open)]
                               (and (= "(" mark) (exempt-head? candidate head)))))
                   (not-any? #(within? % (start place)) ns-forms))]
    place))

(defn- named-module-edges
  "Who holds a namespace by its name can reach every definition in it."
  [owner ids-by-ns from {:keys [module] :as place}]
  (let [v (owner (assoc place :from from))]
    (for [t (cons (module-id module) (ids-by-ns module))
          :when (not= t v)]
      (edges/edge v t :names-at-run-time))))

(defn- usage-edges
  "`exported?` says of a [namespace name] that only an exported clj-kondo config
  knows it: its text and what it uses are the module's."
  [uncertain? exported? owner definition-ids ids-by-name modules symbols-by-file u]
  (let [v (owner u)
        target (definition-id (:to u) (:name u))
        qualified (if (:to u) (str (:to u) "/" (:name u)) (str (:name u)))]
    (cond
      (contains? definition-ids target)
      (if (:defmethod u)
        (edges/implements-edges v target)
        [(edges/edge v target :uses)])

      ;; a var of the project that the analysis has no definition for: an
      ;; unresolved var, possibly silenced by an inline ignore, so uncertain
      (contains? modules (:to u))
      (cond-> [(edges/edge v (module-id (:to u)) :uses)]
        (not (exported? [(:to u) (symbol (str (:name u)))])) (conj (edges/unresolved-edge v)))

      ;; an unknown name: every definition that has it
      (= :clj-kondo/unknown-namespace (:to u))
      (for [t (ids-by-name (str (:name u)))] (edges/edge v t :uses))

      (uncertain? qualified)
      [(edges/unresolved-edge v)]

      (and (core? (:to u)) (contains? lookup-vars (:name u)))
      (lookup-edges owner symbols-by-file u)

      (and (core? (:to u)) (contains? open-vars (:name u)))
      [(edges/unresolved-edge v)])))

(def ^:private unresolved-finding-types
  "clj-kondo findings that say a name could not be resolved to a definition."
  #{:unresolved-symbol :unresolved-var :unresolved-namespace})

(defn- unresolved-findings-edges
  "An unresolved reference is an uncertain lookup: it moves its owner on every
  change. clj-kondo reports these findings only for names it could not
  resolve, so local bindings and syntax-quoted gensyms are not among them.
  `analyze` hands clj-kondo a copy of each file with the hiding keywords
  neutralized, so config, ns metadata, a call's config and inline ignores do
  not silence them. A file with several namespaces has no single owner outside
  its definitions, so every namespace of the file is marked."
  [owner ns-by-file findings]
  (for [f findings
        :when (and (contains? unresolved-finding-types (:type f))
                   (:filename f) (:row f) (:col f))
        :let [nses (get ns-by-file (:filename f))]
        :when (seq nses)
        v (let [v (owner (assoc f :from (first nses)))]
            (if (contains? (set (map module-id nses)) v)
              (map module-id nses)
              [v]))]
    (edges/unresolved-edge v)))

(defn- impl-edges
  "An implementer and what it implements reach each other. A caller of the
  method may land in any implementation."
  [owner definition-ids i]
  (let [v (owner (assoc i :from (:impl-ns i)))]
    (for [n [(:protocol-name i) (:method-name i)]
          :let [t (when (and n (:protocol-ns i)) (definition-id (:protocol-ns i) n))]
          :when (and t (contains? definition-ids t) (not= t v))
          e (edges/implements-edges v t)]
      e)))

(defn- class-edges
  "A class made by a record or type of the project, used by its class name."
  [owner definition-ids modules c]
  (let [^String class-name (str (:class c))
        dot (.lastIndexOf class-name ".")]
    (when (pos? dot)
      (let [ns-name (str/replace (subs class-name 0 dot) "_" "-")
            t (definition-id ns-name (subs class-name (inc dot)))]
        (cond
          (contains? definition-ids t) [(edges/edge (owner c) t :uses)]
          (contains? modules (symbol ns-name))
          [(edges/edge (owner c) (module-id ns-name) :uses)])))))

(defn- host-edges
  "A class or a module of the host that is one of the uncertain names, used
  outside the ns form. clj-kondo reports the module os as the class \".os\", and
  [pathlib :as pl] as \"pathlib.pl\": the name is any leading part of that."
  [uncertain? owner ns-forms c]
  (when (and (some uncertain? (rest (reductions #(if (= "" %1) %2 (str %1 "." %2)) ""
                                                (enumeration-seq (StringTokenizer. (str (:class c)) ".")))))
             (not-any? #(and (= (:filename %) (:filename c)) (within? % (start c))) ns-forms))
    [(edges/unresolved-edge (owner c))]))

(defn- interface-text [d]
  (pr-str [(sort (:fixed-arities d)) (:varargs-min-arity d) (boolean (:macro d))]))

(defn- schema-index
  "The malli adapter's by-def map, keyed by definition id, refs as definition
  ids."
  [malli-out]
  (into {}
        (map (fn [[[n v] {:keys [schema-texts unreadable? refs]}]]
               [(definition-id (str n) (str v))
                {:schema-texts schema-texts
                 :unreadable? (boolean unreadable?)
                 :refs (set (map (fn [[ns-s name-s]]
                                   (definition-id (str ns-s) (str name-s)))
                                 refs))}]))
        (:by-def malli-out)))

(defn- definition-refs
  "[definition-id -> set of definition ids named inside its span], from
  clj-kondo's var-usages, for plain defs only (a schema made of plain defs,
  any depth). A defn's body refs are not interface references."
  [definitions definition-ids usages-by-file]
  (into {}
        (for [d definitions
              :when (contains? #{"def" "defonce"} (some-> (:defined-by d) name))
              :let [id (definition-id (:ns d) (:name d))
                    refs (into #{}
                                (keep (fn [u]
                                        (let [t (definition-id (:to u) (:name u))]
                                          (when (and (contains? definition-ids t)
                                                     (not= t id)
                                                     (within? d (start u)))
                                            t))))
                                (get usages-by-file (:filename d)))]
              :when (seq refs)]
          [id refs])))

(defn- closure-texts
  "The text of every definition a schema's references reach, the references
  included: a schema naming a plain definition stands for what that
  definition says, transitively. Cycles stop at the first visit."
  [refs-by-def def-texts start-refs]
  (loop [queue (vec start-refs) seen #{} acc {}]
    (if-let [k (peek queue)]
      (if (contains? seen k)
        (recur (pop queue) seen acc)
        (recur (into (pop queue) (remove seen (get refs-by-def k)))
               (conj seen k)
               (assoc acc k (get def-texts k ""))))
      acc)))

(defn- definition-interface [ds schema-info closure]
  (let [arities (vec (distinct (map interface-text ds)))]
    (if schema-info
      (pr-str (conj arities
                    (cond-> {:schemas (vec (sort (distinct (:schema-texts schema-info))))}
                      (seq closure) (assoc :referenced (vec (sort-by first closure)))
                      (:unreadable? schema-info) (assoc :unreadable? true))))
      (pr-str arities))))

(defn- module-subject [lines texts definitions-by-file extra-spans [ns-name ds]]
  (let [files (sort (distinct (map :filename ds)))]
    (subject/make
     {:id (module-id ns-name) :kind :module :lang lang :module (str ns-name)
      :file (first files)
      :body (pr-str (mapv #(outside (lines %) (texts %)
                                    (concat (definitions-by-file %) (get extra-spans %)))
                          files))})))

(defn- definition-subject [lines texts [id ds] schema-by-id closure-of]
  (let [d (first ds)
        s (get schema-by-id id)
        refs (when s (closure-of (:refs s)))]
    (subject/make
     {:id id :lang lang :module (str (:ns d)) :name (str (:name d)) :file (:filename d)
      :kind (if (or (:protocol-name d)
                    ;; clj-kondo leaves :defined-by out for a macro linted as
                    ;; clj-kondo.lint-as/def-catch-all
                    (contains? #{"defprotocol" "defmulti"} (some-> (:defined-by d) name)))
              :dispatch
              :definition)
      :interface (definition-interface ds s refs)
      :body (pr-str (vec (distinct (map #(cut (lines (:filename %)) (texts (:filename %)) %)
                                        ds))))})))

(defn- test-subject [file-of ns-name]
  (subject/make {:id (test-id ns-name) :kind :test :lang lang :module (str ns-name)
                 :file (file-of ns-name)}))

(defn ->graph
  "The neutral graph of an analysis.
    :analysis    clj-kondo's :analysis map
    :texts       file name -> text, for every source file
    :test-file?  predicate on a file name
    :unresolved  file names clj-kondo could not read
    :findings    clj-kondo findings; an unresolved name in one is an uncertain
                 lookup, so its owner is moved by every change
    :path?       predicate on a string: is it a path of the project? A string
                 that names one is an uncertain lookup
    :names       optional, the :names of a murmuration.dialect: its :uncertain
                 names are uncertain lookups beside `file-vars`
    :exported    optional, the :names and the :analysis of
                 murmuration.adapter.kondo-exports/explain. They add edges and
                 no subject: what an exported config says a macro defines stays
                 text of its module
  A source file that gives no namespace is unresolved too."
  [{:keys [analysis texts test-file? unresolved findings source-tool path? names exported]
    :or {path? (constantly false)}}]
  (let [both (fn [part] (concat (get analysis part) (get-in exported [:analysis part])))
        exported? (set (:names exported))
        uncertain? (dialect/uncertain? (update names :uncertain (fnil into #{}) file-vars))
        definitions (filter #(contains? texts (:filename %)) (:var-definitions analysis))
        namespaces (:namespace-definitions analysis)
        modules (set (map :name namespaces))
        ns-by-file (update-vals (group-by :filename namespaces)
                                (fn [ns] (vec (distinct (map :name ns)))))
        by-id (group-by #(definition-id (:ns %) (:name %)) definitions)
        definition-ids (set (keys by-id))
        ids-by-name (merge-with into
                                (update-vals (group-by (comp str :name) definitions)
                                             (fn [ds] (into #{} (map #(definition-id (:ns %) (:name %))) ds)))
                                (update-vals (group-by (comp str second) exported?)
                                             (fn [names] (into #{} (map (comp module-id first)) names))))
        ids-by-ns (update-vals (group-by :ns definitions)
                               (fn [ds] (distinct (map #(definition-id (:ns %) (:name %)) ds))))
        symbols-by-file (group-by :filename (:symbols analysis))
        usages-by-file (group-by :filename (:var-usages analysis))
        owner (owner-fn definitions)
        lines (update-vals texts offsets)
        silent (remove (set (map :filename namespaces)) (keys texts))
        test-spaces (filter (comp test-file? :filename) namespaces)
        tests (distinct (map :name test-spaces))
        test-file (update-vals (group-by :name test-spaces) (comp :filename first))
        test-module? (set tests)
        ;; malli function schemas: interface text, not module text
        definition-set (set (for [d definitions]
                              [(:ns d) (symbol (str (:name d)))]))
        malli-schemas (malli/schemas {:analysis analysis :texts texts
                                      :definitions definition-set})
        schema-by-id (schema-index malli-schemas)
        def-texts (into {} (for [[id ds] by-id]
                             [id (pr-str (vec (distinct
                                               (map #(cut (lines (:filename %)) (texts (:filename %)) %)
                                                    ds))))]))
        refs-by-id (merge-with into
                               (definition-refs definitions definition-ids usages-by-file)
                               (update-vals schema-by-id :refs))
        closure-of (fn [refs] (closure-texts refs-by-id def-texts refs))
        schema-spans-by-file (group-by :filename (filter (every-pred :known? :readable?)
                                                         (:forms malli-schemas)))
        unresolved-schema-edges (for [id (keys schema-by-id)
                                      :when (:unreadable? (schema-by-id id))]
                                  (edges/unresolved-edge id))]
    (edges/graph
     {:lang lang
      :subjects (concat (map #(module-subject lines texts (group-by :filename definitions)
                                               schema-spans-by-file %)
                             (group-by :name namespaces))
                        (map #(definition-subject lines texts % schema-by-id closure-of) by-id)
                        (map #(test-subject test-file %) tests))
      :tests (map test-id tests)
      :unresolved (sort (distinct (concat unresolved silent)))
      :source-tool source-tool
      :edges
      (distinct
       (concat
        unresolved-schema-edges
        (for [d definitions]
          (edges/edge (definition-id (:ns d) (:name d)) (module-id (:ns d)) :requires))
        (for [u (both :namespace-usages)
              :when (and (contains? modules (:to u)) (not= (:from u) (:to u)))]
          (edges/edge (module-id (:from u)) (module-id (:to u)) :requires))
        (for [t tests] (edges/edge (test-id t) (module-id t) :uses))
        (for [d definitions :when (test-module? (:ns d))]
          (edges/edge (test-id (:ns d)) (definition-id (:ns d) (:name d)) :uses))
        (sibling-edges definitions)
        (mapcat #(usage-edges uncertain? exported? owner definition-ids ids-by-name modules
                              symbols-by-file %)
                (both :var-usages))
        (unresolved-findings-edges owner ns-by-file findings)
        (mapcat #(symbol-edges owner definition-ids modules %) (:symbols analysis))
        (for [[filename forms] (group-by :filename namespaces)
              place (named-modules modules filename (texts filename) forms)
              e (named-module-edges owner ids-by-ns (:name (first forms)) place)]
          e)
        (for [[filename nses] ns-by-file
              place (named-paths path? filename (texts filename)
                                 (for [n nses
                                       f (:namespace-definitions analysis)
                                       :when (= (:name f) n)]
                                   f))]
          (edges/unresolved-edge (owner (assoc place :from (first nses)))))
        (mapcat #(impl-edges owner definition-ids %) (both :protocol-impls))
        (mapcat #(class-edges owner definition-ids modules %) (both :java-class-usages))
        (mapcat #(host-edges uncertain? owner namespaces %) (both :java-class-usages))))})))

;; ---------------------------------------------------------------- boundary

(defn same-basis?
  "Do two deps.edn texts say the same to a run with `aliases`? Other aliases,
  such as the one that builds the jar, do not reach a test. False when one of
  them cannot be read."
  [old-text new-text aliases]
  (let [basis (fn [text] (update (edn/read-string text) :aliases select-keys aliases))]
    (try (= (basis old-text) (basis new-text))
         (catch Exception _ false))))

(defn source-file? [path]
  (boolean (some #(str/ends-with? path %) [".clj" ".cljc" ".cljs"])))

(defn- relative [root file]
  (str (.relativize (.toPath (io/file root)) (.toPath (io/file file)))))

(defn- source-files [syntax root paths]
  (for [p (distinct paths)
        ^java.io.File f (file-seq (io/file root p))
        :when (and (.isFile f)
                   (dialect/source? syntax (.getName f))
                   (not (str/includes? (str f) "/.clj-kondo/")))]
    (.getCanonicalPath f)))

(def ^:private kondo-config
  {:output {:canonical-paths true
            :analysis {:var-definitions {:meta true}
                       :var-usages true
                       :namespace-definitions true
                       :namespace-usages true
                       :protocol-impls true
                       :java-class-usages true
                       :symbols true}}})

(def ^:private unresolved-linters
  "Linters that report a name the analysis could not resolve. The adapter reads
  every unresolved reference as an uncertain lookup, so they are forced on
  whatever the project configuration says; the project's own lint-as, hooks and
  :config-in-ns are kept. Their :exclude is clj-kondo's own default, so the
  exclusions clj-kondo ships (such as clojure.test/is [thrown? thrown-with-msg?])
  are kept and exclusions the project or its imported configs add are dropped.
  A silenced name is still reported, repeats included."
  [:unresolved-symbol :unresolved-var :unresolved-namespace])

(defn- default-exclude
  "The :exclude clj-kondo ships with a linter, or nil when none."
  [linter]
  (get-in kondo-config/default-config [:linters linter :exclude]))

(defn- force-unresolved
  "Force each unresolved linter on: level warning, clj-kondo's default
  exclusions, duplicates reported. The map carries :replace so a merge with the
  project's own linters replaces its value instead of adding to it."
  [linters]
  (reduce (fn [m k]
            (assoc m k (with-meta (cond-> {:level :warning :report-duplicates true}
                                    (default-exclude k) (assoc :exclude (default-exclude k)))
                         {:replace true})))
          linters unresolved-linters))

(defn- kondo-settings
  "The analysis settings with the project's config-dir merged in. A project
  that silences the unresolved linters still gets them reported, and every
  repeated unresolved name is reported, not only the first in a namespace.
  The project's :lint-as, hooks and :config-in-ns / :config-in-call are kept,
  except that those two get the unresolved linters forced on as well and lose
  an :ignore of their own. clj-kondo's built-in exclusions of the forced
  linters are kept; exclusions the project or its imported configs add are
  dropped."
  [root]
  (let [cfg-dir (io/file root ".clj-kondo")
        base (if (.isDirectory cfg-dir)
               (kondo/resolve-config cfg-dir {})
               (kondo/resolve-config (io/file (str (io/file root ".murmuration-no-config"))) {}))
        force-scope (fn [m]
                      (when m
                        (update-vals m (fn [c]
                                         (-> c
                                             (dissoc :ignore)
                                             (update :linters force-unresolved)
                                             (with-meta {:replace true}))))))]
    (-> base
        (update :linters force-unresolved)
        (update :config-in-ns force-scope)
        (update :config-in-call force-scope)
        (assoc :output (:output kondo-config))
        (assoc :repro true))))

(defn- unhide
  "Replace the clj-kondo keywords that hide an unresolved name with keywords of
  the same length, so every row and column stays where it was."
  ^String [^String text]
  (-> text
      (str/replace ":clj-kondo/ignore" ":clj-kondo/ignorx")
      (str/replace ":clj-kondo/config" ":clj-kondo/confix")
      ;; the same keys written as a namespaced map, #:clj-kondo{:ignore [...]}
      (str/replace #"#:clj-kondo(?=[\s,]*\{)" "#:clj-kondx")))

(defn- hides?
  "Does this text hold a keyword that could silence an unresolved name?"
  [^String text]
  (or (str/includes? text "#:clj-kondo")
      (str/includes? text "clj-kondo/ignore")
      (str/includes? text "clj-kondo/config")))

(defn- delete-tree [f]
  (doseq [x (reverse (file-seq (io/file f)))]
    (io/delete-file x true)))

(defn- readings
  "What clj-kondo has to read for the file `f` with `text`: one map
  {:path :text :undecided} for each reading. clj-kondo picks its language by the
  extension, and reads one of its own as it is when the dialect reads it the
  same way; for any other reader the branches are chosen here and the path gets
  an extension that clj-kondo knows."
  [syntax f text]
  (let [ext (dialect/extension syntax f)
        readers (get syntax ext)]
    (if (= (set readers) (set (get (:syntax default-dialect) ext)))
      [{:path f :text text
        ;; Clojure itself has no feature but its own; the reader of a dialect may
        :undecided (when-not (= syntax (:syntax default-dialect))
                     (mapcat #(:undecided (branches/select text %)) readers))}]
      (for [[i features] (map-indexed vector readers)
            :let [host (if (or (= ".cljs" ext) (contains? features :cljs)) ".cljs" ".clj")
                  read (branches/select text features)]]
        (assoc read :path (if (and (= ext host) (= text (:text read)))
                            f
                            (str f "." i host)))))))

(defn- lint-files
  "The files to give clj-kondo, as {:lint path :file original :undecided}. A file
  that clj-kondo cannot read as the dialect does, or that holds a keyword that
  can hide an unresolved name, is copied, with its :clj-kondo/ignore and
  :clj-kondo/config keywords made harmless, under `dir` in a numbered
  subdirectory per root (0 is `root`, 1 is `outside`), keeping its relative path
  there; every other file is linted where it is."
  [syntax dir root outside files texts]
  (vec (for [f files
             {:keys [path text undecided]} (readings syntax f (get texts f))]
         (if (and (= path f) (not (hides? text)))
           {:lint f :file f :undecided undecided}
           (let [[n r] (if (and outside (str/starts-with? f (str outside "/")))
                         [1 outside]
                         [0 root])
                 copy (io/file dir (str n) (relative r path))]
             (io/make-parents copy)
             (spit copy (unhide text))
             {:lint (.getCanonicalPath copy) :file f :undecided undecided})))))

(defn- word-at
  "The word of `text` that begins at a place."
  [line-offsets ^String text place]
  (let [from (offset line-offsets text (start place))]
    (loop [i from]
      (if (or (= i (count text))
              (Character/isWhitespace (.charAt text i))
              (str/includes? "()[]{}\",;" (str (.charAt text i))))
        (subs text from i)
        (recur (inc i))))))

(defn- head-of
  "The word right after the opening parenthesis when only one word and space
  stand between it and a place: the head of the form whose first argument
  begins there. nil when there is none."
  [line-offsets ^String text place]
  (let [from (offset line-offsets text (start place))
        open (.lastIndexOf text "(" (int (max 0 (dec from))))
        words (when (<= 0 open) (line-words (subs text (inc open) from)))
        [head & more] (map second words)]
    (when (and head
               (every? #(or (str/blank? %) (= "," %)) more)
               (not (str/blank? head)))
      head)))

(defn- unread?
  "Does this finding say that clj-kondo could not read the file? Where imports
  name modules of the host, a complaint about the form of one does not."
  [{:keys [imports]} finding]
  (and (= :syntax (:type finding))
       (not (and (= :modules imports)
                 (= "Expected: class symbol" (:message finding))))))

(defn path-predicate
  "A predicate on a string: does the string name a path of the project? True
  when, taken relative to `root`, it is an existing file or directory inside
  `root`, or when it is an existing FILE below one of the source directories
  `paths` and `test-paths` (a file named relative to a source directory).
  A directory counts only relative to the root. `root` may be relative (the
  command line passes \".\"). Empty and blank strings are false, as is an
  absolute path outside the root and a path that leaves it with \"..\". A
  string that names the root itself (\".\" or \"./\") is true. Never throws."
  ([root] (path-predicate root nil nil))
  ([root paths test-paths]
   (let [root-path (.normalize (.toAbsolutePath (.toPath (io/file root))))
         dirs (for [d (concat paths test-paths)
                    :let [p (.normalize (.resolve root-path ^String d))]
                    :when (.isDirectory (.toFile p))]
                p)]
     (fn [s]
       (try
         (boolean
          (and (string? s)
               (not (str/blank? s))
               (let [p (.normalize (.resolve root-path ^String s))]
                 (or (and (.startsWith p root-path)
                          (.exists (.toFile p)))
                     (some (fn [d]
                             (let [q (.normalize (.resolve d ^String s))]
                               (and (.startsWith q d)
                                    (.isFile (.toFile q)))))
                           dirs)))))
         (catch Exception _ false))))))

(defn- lint
  "clj-kondo's reading of `files`, as {:plain reading}. With `exports` (see
  murmuration.adapter.kondo-exports) and a macro in the files that they explain,
  the files are read a second time with them, and :explained is what that
  reading adds. A hook that fails is one line to `say`, and its names stay
  unresolved; after one that does not end the exports are not used again."
  [root files exports say]
  (let [settings (kondo-settings root)
        read-with (fn [config more]
                    (kondo/run! (merge {:lint files
                                        :config-dir (str (io/file root ".clj-kondo"))
                                        :cache false
                                        :repro true
                                        :config config}
                                       more)))
        began (System/nanoTime)
        plain (read-with settings nil)
        plain-ms (quot (- (System/nanoTime) began) 1000000)
        given-up (:given-up exports)
        exports (when (and exports (not (some-> given-up deref)))
                  (exports/under exports settings))]
    (if-not (and exports (exports/uses? exports settings plain))
      {:plain plain}
      (let [config (assoc-in (exports/add settings exports) [:output :analysis :locals] true)
            {with :reading :keys [failed]}
            (exports/reading #(read-with config {:file-analyzed-fn %}) (exports/limit-ms plain-ms))]
        (if failed
          (do (some-> given-up (reset! true))
              (say (exports/unused failed))
              {:plain plain})
          (do (doseq [what (exports/failures plain with)]
                (say (str "murmuration: an exported clj-kondo hook failed, its names stay unknown: " what)))
              {:plain plain :explained (exports/explain plain with)}))))))

(defn analyze
  "Analyse the source files under `paths` and `test-paths` of the checkout
  `root`. Returns a graph; file names are relative to `root`, so two checkouts
  of one repository can be compared. `outside` is a directory with the source of
  the dependencies that call back into the project (see
  murmuration.adapter.classpath): part of the graph, never a test.

  clj-kondo is given a temporary copy of every file whose text holds a keyword
  that can hide an unresolved name (:clj-kondo/ignore, :clj-kondo/config), the
  keyword replaced by a harmless one of the same length. So a project cannot
  hide a name it cannot resolve, by config, ns metadata, a call's config, a
  reader conditional or an inline ignore, and every name clj-kondo reports comes
  to the graph as a finding of its owner. Hashes and texts come from the
  original files, and the copy is deleted afterwards, also on an exception.

  `dialect` is a murmuration.dialect, of which only :syntax and :names are read;
  `default-dialect` when absent.

  `exports` are the clj-kondo configs the dependencies export (see
  murmuration.adapter.kondo-exports), nil for none; `say` prints a line about
  one that fails."
  [{:keys [root paths test-paths outside dialect exports say]}]
  (let [{:keys [syntax names]} (or dialect default-dialect)
        root (.getCanonicalFile (io/file root))
        outside (some-> outside io/file .getCanonicalFile)
        files (concat (source-files syntax root (concat paths test-paths))
                      (when outside (source-files syntax outside ["."])))
        texts (into {} (map (juxt identity slurp)) files)
        rel (fn [f]
              (if (and outside (str/starts-with? f (str outside "/")))
                (str "outside:" (relative outside f))
                (relative root f)))
        dir (.toFile (Files/createTempDirectory "murmuration-kondo" (make-array FileAttribute 0)))]
    (try
      (let [given (lint-files syntax dir root outside files texts)
            copies (into {} (map (juxt :lint :file)) given)
            known? (dialect/known? names)
            vouched? (fn [{:keys [filename type] :as finding}]
                       (and (contains? unresolved-finding-types type)
                            (when-let [text (get texts (get copies filename))]
                              (let [at (offsets text)]
                                (known? (word-at at text finding)
                                        (head-of at text finding))))))
            say (or say println)
            {:keys [plain explained]} (lint root (map :lint given) exports say)
            orig (fn [f] (get copies f f))
            rename #(cond-> % (:filename %) (update :filename (comp rel orig)))
            graph-of
            (fn [findings exported]
              (->graph {:analysis (update-vals (:analysis plain) #(map rename %))
                        :exported (some-> exported (update :analysis update-vals #(map rename %)))
                        :texts (update-keys texts rel)
                        :test-file? (fn [f] (boolean (some #(str/starts-with? f (str % "/")) test-paths)))
                        :unresolved (for [f findings :when (unread? names f)] (rel (orig (:filename f))))
                        ;; a branch nobody can choose hides names like an unresolved one
                        :findings (concat (map rename (remove vouched? findings))
                                          (for [{:keys [file undecided]} given
                                                [row col] undecided]
                                            {:type :unresolved-symbol :filename (rel file)
                                             :row row :col col}))
                        :names names
                        :path? (path-predicate root paths test-paths)
                        :source-tool {:name "clj-kondo"}}))]
        (or (when explained
              (try (graph-of (:findings explained) explained)
                   (catch Exception e
                     (say (exports/unused e))
                     nil)))
            (graph-of (:findings plain) nil)))
      (finally
        (delete-tree dir)))))
