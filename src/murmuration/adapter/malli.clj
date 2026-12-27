(ns murmuration.adapter.malli
  "Read malli function schemas statically, without malli.

  A function schema is the :malli/schema metadata of a definition and every
  top-level (m/=> var schema) call. A schema is read statically only when
  everything in it is accounted for: literals, collections of them, and
  symbols that stand at a reference clj-kondo resolved. Anything else (an
  expression, a reader conditional, an auto-resolved ::keyword, an unknown
  tag, an unknown symbol) makes it unreadable and the Clojure adapter fails
  open: the definition it names gets an unresolved edge and is moved by every
  change, and the form stays in the module text.

  References in a schema are resolved by clj-kondo's var-usages at their
  position, so a name brought in by :refer (with or without :rename) or :use
  resolves to the namespace that defines it.

  Pure: takes clj-kondo's analysis and the file texts; nothing is evaluated
  and nothing is loaded."
  (:require [clojure.string :as str]))

(defn- quote-unwrap [x]
  (if (and (seq? x) (= 'quote (first x)) (= 2 (count x)))
    (second x)
    x))

(defn- reader-cond? [x]
  (instance? clojure.lang.ReaderConditional x))

(defn- static-schema?
  "Is this schema value plain data? A literal, a symbol and a collection of
  plain data are. A list is an expression evaluated at run time, and a reader
  conditional can hold one, so neither is."
  [x]
  (cond
    (reader-cond? x) false
    (seq? x) false
    (map? x) (every? (fn [[k v]] (and (static-schema? k) (static-schema? v))) x)
    (coll? x) (every? static-schema? x)
    :else true))

(defn- offsets [^String text]
  (loop [i 0 acc [0]]
    (let [n (.indexOf text "\n" (int i))]
      (if (neg? n) acc (recur (inc n) (conj acc (inc n)))))))

(defn- offset [line-offsets text [row col]]
  (min (count text)
       (+ (get line-offsets (dec row) (count text)) (dec col))))

(defn- span-text [line-offsets text {:keys [row col end-row end-col]}]
  (when (and text line-offsets row col end-row end-col)
    (subs text
          (offset line-offsets text [row col])
          (offset line-offsets text [end-row end-col]))))

(defn- read-form [text]
  (try
    (binding [*read-eval* false]
      (let [r (java.io.PushbackReader. (java.io.StringReader. text))
            opts {:eof nil :read-cond :preserve}
            f (read opts r)
            more (read opts r)]
        (when (and (some? f) (nil? more)) f)))
    (catch Throwable _ nil)))

(defn- pos [m] [(or (:row m) 1) (or (:col m) 1)])

(defn- within? [span m]
  (let [s (pos span)
        e [(or (:end-row span) 1000000) (or (:end-col span) 1000000)]
        p (pos m)]
    (and (not (pos? (compare s p)))
         (neg? (compare p e)))))

(defn- same-usage? [a b]
  (and (some? a) (some? b)
       (= (:filename a) (:filename b))
       (= (:row a) (:row b)) (= (:col a) (:col b))
       (= (:to a) (:to b)) (= (:name a) (:name b))))

(defn- span-usages [usages u]
  (->> usages
       (filter #(and (= (:filename %) (:filename u))
                     (not (same-usage? % u))
                     (within? u %)))
       (sort-by pos)))

(defn- key-of [ns-s name-s]
  [(symbol (str ns-s)) (symbol (str name-s))])

(defn- known-target [defs v]
  (when v
    (let [k (key-of (:to v) (:name v))]
      (when (contains? defs k) k))))

(defn- syntactic-target [from aliases s defs]
  (when (symbol? s)
    (let [n (namespace s)
          ns-sym (if n
                   (get aliases (symbol n) (symbol n))
                   (symbol (str from)))
          k [ns-sym (symbol (name s))]]
      (when (contains? defs k) k))))

(defn- symbols-in [x]
  (cond
    (reader-cond? x) (symbols-in (:form x))
    (symbol? x) [x]
    (map? x) (mapcat (fn [[k v]] (concat (symbols-in k) (symbols-in v))) x)
    (coll? x) (mapcat symbols-in x)
    :else nil))

(def ^:private delimiters (set " \t\r\n,()[]{}\";`~@^\\"))

(defn- token-at
  "The symbol as it is written where a reference stands: s/Item, or It for a
  name brought in by :rename."
  [line-offsets ^String text m]
  (let [i (offset line-offsets text [(or (:name-row m) (:row m)) (or (:name-col m) (:col m))])
        part? #(not (contains? delimiters (.charAt text (int %))))
        from (loop [a i] (if (and (pos? a) (part? (dec a))) (recur (dec a)) a))
        to (loop [b i] (if (and (< b (count text)) (part? b)) (recur (inc b)) b))]
    (str/replace (subs text from to) #"^(?:#?')+" "")))

(defn- resolved? [u]
  (and (:to u) (not= :clj-kondo/unknown-namespace (:to u))))

(def ^:private malli-predicates
  "The symbols malli.core/predicate-schemas of malli 0.20.4 registers on every
  platform: the clojure.core predicates a quoted schema may name."
  '#{any? some? number? integer? int? pos-int? neg-int? nat-int? pos? neg?
     float? double? boolean? string? ident? simple-ident? qualified-ident?
     keyword? simple-keyword? qualified-keyword? symbol? simple-symbol?
     qualified-symbol? uuid? uri? inst? seqable? indexed? map? vector? list?
     seq? char? set? nil? false? true? zero? coll? associative? sequential?
     ifn? fn? empty?})

(defn- accounted-for?
  "Does every symbol of this schema stand for a reference clj-kondo resolved?
  `tokens` are the symbols as written at those references. One that is not
  among them could mean anything, so the schema is not readable. In a quoted
  schema a symbol is data: malli looks it up in its registry, not in the
  namespace, so an unqualified name of a malli predicate that the schema's own
  namespace does not define is accounted for too."
  [tokens schema quoted? schema-ns defs]
  (every? (fn [s]
            (or (contains? tokens (str s))
                (and quoted?
                     (nil? (namespace s))
                     (contains? malli-predicates s)
                     (not (contains? defs [(symbol (str schema-ns)) s])))))
          (symbols-in schema)))

(defn- arrow-forms
  "Every malli.core/=> call, read from the span clj-kondo reports. The target
  is the first reference inside the call, when it is written as the call's
  first argument, so a :refer or :rename'd name resolves to the namespace that
  defines it and an unknown target is never taken from the schema."
  [{:keys [var-usages occurrences-by-file texts offsets-by-file aliases-for defs]}]
  (for [u var-usages
        :when (and (= 'malli.core (:to u)) (= '=> (:name u)))]
    (let [fname (:filename u)
          text (get texts fname)
          form-text (span-text (get offsets-by-file fname) text u)
          form (when form-text (read-form form-text))
          call? (boolean (and (seq? form)
                              (= "=>" (some-> (first form) name))
                              (>= (count form) 3)))
          span (span-usages (get occurrences-by-file fname) u)
          token #(token-at (get offsets-by-file fname) text %)
          ;; a form the reader rejects still names its target in the text
          written (if call?
                    (str (second form))
                    (second (re-find #"^\(\s*\S+\s+([^\s,;()\[\]{}\"]+)" (or form-text ""))))
          target-usage (when (and (seq span) (= written (token (first span))))
                         (first span))
          tokens (into #{} (comp (filter resolved?) (map token)) span)
          target (or (known-target defs target-usage)
                     (when call? (syntactic-target (:from u) (aliases-for fname)
                                                   (second form) defs)))
          raw-schema (when call? (nth form 2))
          schema (when call? (quote-unwrap raw-schema))
          quoted? (boolean (and raw-schema (not= raw-schema schema)))
          auto-kw? (boolean (and form-text (str/includes? form-text "::")))
          readable? (boolean (and call? (some? schema)
                                  (static-schema? schema) (not auto-kw?)
                                  (accounted-for? tokens schema quoted? (:from u) defs)))
          schema-text (when (and call? (some? schema) (not auto-kw?))
                        (pr-str schema))
          refs (into #{}
                     (for [v span
                           :when (not (same-usage? v target-usage))
                           :let [k (known-target defs v)]
                           :when k]
                       k))]
      {:filename fname
       :row (:row u) :col (:col u)
       :end-row (:end-row u) :end-col (:end-col u)
       :from (:from u)
       :target target
       :target-ok? (boolean target)
       :schema-text schema-text
       :readable? readable?
       :refs refs})))

(defn- metadata-schemas
  "Every definition with :malli/schema metadata. A reference belongs to the
  schema when it is written like one of the schema's symbols."
  [var-definitions occurrences-by-file texts offsets-by-file defs]
  (for [d var-definitions
        :let [m (:meta d)]
        :when (and (map? m) (contains? m :malli/schema))
        :let [raw (:malli/schema m)
              v (quote-unwrap raw)
              quoted? (not= raw v)]
        :when (some? v)]
    (let [fname (:filename d)
          names (set (map str (symbols-in v)))
          token #(token-at (get offsets-by-file fname) (get texts fname "") %)
          named (filter #(and (within? d %) (resolved? %) (contains? names (token %)))
                        (get occurrences-by-file fname))
          refs (into #{} (keep #(known-target defs %)) named)
          readable? (and (static-schema? v)
                         (accounted-for? (set (map token named)) v quoted? (:ns d) defs))]
      {:ns (:ns d)
       :name (symbol (str (:name d)))
       :filename (:filename d)
       :schema-form v
       :schema-text (when readable? (pr-str v))
       :readable? readable?
       :refs refs})))

(defn schemas
  "Read every malli function schema of the project.
    :analysis     clj-kondo's analysis (:var-definitions with :meta,
                  :var-usages, :symbols, :namespace-usages)
    :texts        filename -> text
    :definitions  set of [ns-sym name-sym] that are definitions of the project
  Returns
    {:by-def {[ns name] {:schema-texts [string ...] :unreadable? bool
                         :refs #{[ns name]}}}
     :forms  [{span :from :target :known? :readable? :schema-text :refs}]}
  Only schemas of a project definition enter :by-def. A form whose target is
  not a project definition stays in the module text; a form that cannot be
  read still names its target when clj-kondo sees the var-usage, and that
  definition is marked unreadable."
  [{:keys [analysis texts definitions]}]
  (let [offsets-by-file (into {} (map (fn [[f t]] [f (offsets t)]) texts))
        usages (:var-usages analysis)
        occurrences-by-file (group-by :filename (concat usages (:symbols analysis)))
        aliases (reduce (fn [m u]
                          (if (:alias u)
                            (assoc-in m [(:filename u) (:alias u)] (:to u))
                            m))
                        {} (:namespace-usages analysis))
        aliases-for (fn [filename] (get aliases filename {}))
        forms (->> (arrow-forms {:var-usages usages
                                 :occurrences-by-file occurrences-by-file
                                 :texts texts
                                 :offsets-by-file offsets-by-file
                                 :aliases-for aliases-for
                                 :defs definitions})
                   (reduce (fn [acc f]
                             (let [k [(:filename f) (:row f) (:col f)
                                      (:end-row f) (:end-col f)]]
                               (if (contains? acc k) acc (assoc acc k f))))
                           {})
                   vals
                   (map (fn [f] (assoc f :known? (boolean (:target-ok? f))))))
        add (fn [by-def k text refs unreadable?]
              (if (and (nil? text) (not unreadable?))
                by-def
                (let [cur (get by-def k {:schema-texts [] :unreadable? false :refs #{}})]
                  (assoc by-def k
                         {:schema-texts (vec (sort (distinct (cond-> (:schema-texts cur)
                                                               text (conj text)))))
                          :unreadable? (or (:unreadable? cur) (boolean unreadable?))
                          :refs (into (:refs cur) refs)}))))
        metas (->> (metadata-schemas (:var-definitions analysis) occurrences-by-file
                                     texts offsets-by-file definitions)
                   (filter #(contains? definitions [(:ns %) (:name %)])))
        by-def1 (reduce (fn [acc m]
                          (add acc [(:ns m) (:name m)] (:schema-text m) (:refs m)
                               (not (:readable? m))))
                        {}
                        metas)
        by-def2 (reduce (fn [acc f]
                          (if (:known? f)
                            (add acc (:target f) (:schema-text f) (:refs f)
                                 (not (:readable? f)))
                            acc))
                        by-def1
                        forms)]
    {:by-def by-def2
     :forms (vec (sort-by (juxt :filename :row :col) forms))}))
