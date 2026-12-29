(ns murmuration.adapter.branches
  "What a reader sees of a text with reader conditionals. clj-kondo reads only
  the :clj and :cljs branches, so for a reader with other features the text is
  given to it with the branches already chosen.

  Every character that is left out becomes a space, so rows and columns stay."
  (:require [clj-kondo.impl.rewrite-clj.node.protocols :as node]
            [clj-kondo.impl.rewrite-clj.parser :as parser]
            [clojure.string :as str]))

(def platforms
  "Features that name a platform. A reader that does not claim one of them does
  not have it. About any other feature, such as :lpy311+ or one that a project
  passes to its reader, nothing is known here."
  #{:clj :cljs :cljr :cljd :cljel :cljn :cljrs :cljw :bb :lpy :jank :rust :phel
    :joker :org.babashka/nbb :squint :cherry :scittle})

(defn- conditional
  "The kind of reader conditional that `n` is, \"?\" or \"?@\", or nil."
  [n]
  (when (= :reader-macro (node/tag n))
    (#{"?" "?@"} (:string-value (first (:children n))))))

(defn- start [n] ((juxt :row :col) (meta n)))
(defn- end [n] ((juxt :end-row :end-col) (meta n)))

(defn- shift [[row col] n] [row (+ col n)])

(defn- choose
  "Of the branches [feature form] in their order: the one a reader with
  `features` takes, or nil, and whether an unknown feature stands before it."
  [features branches]
  (let [takes? (fn [[k _]] (or (= :default (:k k)) (contains? features (:k k))))
        [before [taken]] (split-with (complement takes?) branches)]
    {:taken taken
     :undecided? (boolean (some (fn [[k _]] (not (contains? platforms (:k k)))) before))}))

(defn- walk
  "The spans to blank below `n`, as [from to] positions, and the places of
  conditionals that cannot be decided."
  [features n]
  (if-let [kind (conditional n)]
    (let [{:keys [taken undecided?]} (choose features (partition 2 (:children (last (:children n)))))
          [k form] taken
          [from to] (cond
                      (nil? taken) [(end n) (end n)]
                      (= "?@" kind) [(shift (start form) 1) (shift (end form) -1)]
                      ;; from the feature on: metadata stands before the form
                      :else [(end k) (end form)])
          below (when form (walk features form))]
      {:blank (concat [[(start n) from] [to (end n)]] (:blank below))
       :undecided (concat (when undecided? [(start n)]) (:undecided below))})
    (let [found (map #(walk features %) (concat (:children n) (:meta n)))]
      {:blank (mapcat :blank found)
       :undecided (mapcat :undecided found)})))

(defn- line-starts [^String text]
  (loop [i 0 acc [0]]
    (let [n (.indexOf text "\n" (int i))]
      (if (neg? n) acc (recur (inc n) (conj acc (inc n)))))))

(defn select
  "`text` as a reader with the set `features` sees it: {:text :undecided}, the
  text as long as before, and the [row col] of each conditional that has a
  feature nobody here knows before the branch that was taken. A text that cannot
  be parsed comes back as it is; whoever analyses it says so."
  [^String text features]
  (if-let [forms (when (str/includes? text "#?")
                   (try (parser/parse-string-all text) (catch Exception _unparsed nil)))]
    (let [{:keys [blank undecided]} (walk features forms)
          starts (line-starts text)
          at (fn [[row col]] (+ (nth starts (dec row)) (dec col)))
          out (StringBuilder. text)]
      (doseq [[from to] blank
              i (range (at from) (at to))
              :when (not (contains? #{\newline \return} (.charAt out i)))]
        (.setCharAt out i \space))
      {:text (str out) :undecided (vec undecided)})
    {:text text :undecided []}))
