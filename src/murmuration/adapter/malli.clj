(ns murmuration.adapter.malli
  "Read malli function schemas statically, without malli.

  A function schema is the :malli/schema metadata of a definition and every
  top-level (m/=> var schema) call. A schema written as data (a literal, a
  symbol, a collection of them, a preserved reader conditional) is read
  statically. A schema built by an expression, or written with syntax this
  reader cannot resolve (an auto-resolved ::keyword, an unknown tag), is
  marked unreadable so the Clojure adapter fails open: the definition it
  names gets an unresolved edge and is moved by every change.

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
  "Is this schema value plain data? A literal, symbol, collection of plain
  data, or a preserved reader conditional is. Any other list is an
  expression evaluated at run time."
  [x]
  (cond
    (reader-cond? x) true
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

(defn- arrow-forms
  "Every malli.core/=> call, read from the span clj-kondo reports. The target
  is resolved from the first reference clj-kondo places inside the call (a
  var-usage or a symbol), so a :refer or :rename'd name resolves to the
  namespace that defines it."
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
          target-usage (first span)
          target (or (known-target defs target-usage)
                     (when call? (syntactic-target (:from u) (aliases-for fname)
                                                   (second form) defs)))
          schema (when call? (quote-unwrap (nth form 2)))
          auto-kw? (boolean (and form-text (str/includes? form-text "::")))
          readable? (boolean (and call? (some? schema)
                                  (static-schema? schema) (not auto-kw?)))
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

(defn- metadata-schemas [var-definitions occurrences-by-file defs]
  (for [d var-definitions
        :let [m (:meta d)]
        :when (and (map? m) (contains? m :malli/schema))
        :let [v (quote-unwrap (:malli/schema m))]
        :when (some? v)]
    (let [names (set (map (fn [s] (str (name s))) (symbols-in v)))
          refs (into #{}
                     (for [u (get occurrences-by-file (:filename d))
                           :when (and (within? d u)
                                      (contains? names (str (:name u))))
                           :let [t (known-target defs u)]
                           :when t]
                       t))
          readable? (static-schema? v)]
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
        metas (->> (metadata-schemas (:var-definitions analysis) occurrences-by-file definitions)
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
