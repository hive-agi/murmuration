(ns murmuration.adapter.malli
  "Read malli function schemas statically, without malli.

  A function schema is the :malli/schema metadata of a definition and every
  top-level (m/=> var schema) call. A schema written as data (a literal, a
  symbol, or a collection of them) is read statically; a schema built by an
  expression is not, and is marked unreadable so the Clojure adapter fails
  open (the definition is moved by every change, never fewer tests).

  Pure: takes clj-kondo's analysis and the file texts; nothing is evaluated
  and nothing is loaded."
  (:require [clojure.string :as str]))

(defn- quote-unwrap [x]
  (if (and (seq? x) (= 'quote (first x)) (= 2 (count x)))
    (second x)
    x))

(defn- static-schema?
  "Is this schema value plain data? A literal or symbol is. A list other than
  (quote x) is an expression evaluated at run time."
  [x]
  (cond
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
            opts {:eof nil :read-cond :allow :features #{:clj}}
            f (read opts r)
            more (read opts r)]
        (when (and (some? f) (nil? more)) f)))
    (catch Throwable _ nil)))

(defn- target-key
  "[ns name] of the var an (m/=> target schema) form registers, with an alias
  of its namespace resolved against `aliases`."
  [from aliases s]
  (let [n (namespace s)
        ns-sym (if n
                 (get aliases (symbol n) (symbol n))
                 (symbol (str from)))]
    [ns-sym (symbol (name s))]))

(defn- arrow-forms
  "Every malli.core/=> call, read from the span clj-kondo reports."
  [var-usages texts offsets-by-file aliases-for]
  (for [u var-usages
        :when (and (= 'malli.core (:to u))
                   (= '=> (:name u)))]
    (let [fname (:filename u)
          text (get texts fname)
          form-text (span-text (get offsets-by-file fname) text u)
          form (when form-text (read-form form-text))
          call? (boolean (and (seq? form)
                              (= "=>" (some-> (first form) name))
                              (>= (count form) 3)
                              (symbol? (second form))))
          target (when call? (target-key (:from u) (aliases-for fname) (second form)))
          schema (when call? (quote-unwrap (nth form 2)))]
      {:filename fname
       :row (:row u) :col (:col u)
       :end-row (:end-row u) :end-col (:end-col u)
       :from (:from u)
       :target target
       :target-ok? call?
       :schema-form schema
       :readable? (boolean (and call? (static-schema? schema)))})))

(defn- metadata-schemas [var-definitions]
  (for [d var-definitions
        :let [m (:meta d)]
        :when (and (map? m) (contains? m :malli/schema))
        :let [v (quote-unwrap (:malli/schema m))]
        :when (some? v)]
    {:ns (:ns d)
     :name (symbol (str (:name d)))
     :filename (:filename d)
     :schema-form v
     :readable? (static-schema? v)}))

(defn- symbols-in [x]
  (cond
    (symbol? x) [x]
    (map? x) (mapcat (fn [[k v]] (concat (symbols-in k) (symbols-in v))) x)
    (coll? x) (mapcat symbols-in x)
    :else nil))

(defn- refs-of
  "The project definitions whose symbols appear in a schema form. A symbol
  without a namespace names a definition of `from`; a namespace that is an
  alias is resolved to the namespace it stands for."
  [from aliases schema definitions]
  (into #{}
        (keep (fn [sym]
                (let [n (namespace sym)
                      ns-sym (if n
                               (get aliases (symbol n) (symbol n))
                               (symbol (str from)))
                      k [ns-sym (symbol (name sym))]]
                  (when (contains? definitions k) k))))
        (symbols-in schema)))

(defn- raw-schema
  "Schema text to hash when the schema form is known. Readable schemas are
  pr-str of the data; an unreadable one is pr-str of its own form, so a
  change of the expression is still a change."
  [v]
  (when (some? v) (pr-str v)))

(defn schemas
  "Read every malli function schema of the project.
    :analysis     clj-kondo's analysis (:var-definitions with :meta,
                  :var-usages, :namespace-usages)
    :texts        filename -> text
    :definitions  set of [ns-sym name-sym] that are definitions of the project
  Returns
    {:by-def {[ns name] {:schema-texts [string ...] :unreadable? bool
                         :refs #{[ns name]}}}
     :forms  [{span :from :target :known? :readable? :schema-form}]}
  Only schemas of a project definition enter :by-def. A form whose target is
  not a project definition stays in the module text; a form that cannot be
  read at all also stays there, so its text never goes unhashed."
  [{:keys [analysis texts definitions]}]
  (let [offsets-by-file (into {} (map (fn [[f t]] [f (offsets t)]) texts))
        aliases (reduce (fn [m u]
                          (if (:alias u)
                            (assoc-in m [(:filename u) (:alias u)] (:to u))
                            m))
                        {} (:namespace-usages analysis))
        aliases-for (fn [filename] (get aliases filename {}))
        add (fn [by-def k text refs unreadable?]
              (if (and (nil? text) (not unreadable?))
                by-def
                (let [cur (get by-def k {:schema-texts [] :unreadable? false :refs #{}})]
                  (assoc by-def k
                         {:schema-texts (vec (sort (distinct (cond-> (:schema-texts cur)
                                                               text (conj text)))))
                          :unreadable? (or (:unreadable? cur) (boolean unreadable?))
                          :refs (into (:refs cur) refs)}))))
        forms (->> (arrow-forms (:var-usages analysis) texts offsets-by-file aliases-for)
                   (reduce (fn [acc f]
                             (let [k [(:filename f) (:row f) (:col f)
                                      (:end-row f) (:end-col f)]]
                               (if (contains? acc k) acc (assoc acc k f))))
                           {})
                   vals
                   (map (fn [f]
                          (let [known? (boolean (and (:target f)
                                                     (contains? definitions (:target f))))]
                            (assoc f :known? known?)))))
        metas (->> (metadata-schemas (:var-definitions analysis))
                   (filter #(contains? definitions [(:ns %) (:name %)])))
        by-def1 (reduce (fn [acc m]
                          (let [k [(:ns m) (:name m)]
                                v (:schema-form m)
                                refs (refs-of (:ns m) (aliases-for (:filename m)) v definitions)]
                            (add acc k (raw-schema v) refs (not (:readable? m)))))
                        {}
                        metas)
        by-def2 (reduce (fn [acc f]
                          (if (:known? f)
                            (let [v (:schema-form f)
                                  refs (refs-of (:from f) (aliases-for (:filename f)) v definitions)]
                              (add acc (:target f) (raw-schema v) refs (not (:readable? f))))
                            acc))
                        by-def1
                        forms)]
    {:by-def by-def2
     :forms (vec (sort-by (juxt :filename :row :col) forms))}))
