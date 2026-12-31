(ns murmuration.edges
  "Neutral edge and graph schemas. An edge :from -> :to means \":from depends
  on :to\"; a change to :to can move :from.

  Edge kinds are neutral:
    :uses               one unit uses another unit's definition
    :requires           a module requires another module
    :implements         a dispatch point and its implementation; written as
                        one edge per direction so a walk stays directional
    :names-at-run-time  a unit names another at run time; an unresolved one
                        is the edge V -> \"*\": V is moved by every change
    :reads-resource     a unit reads a resource
    :affects-all        the whole-domain edge \"*\" -> V: a move of V moves
                        every subject (an :affects-all trigger)

  One form each, refused otherwise in the schema:
    V -> \"*\"  :names-at-run-time   V is moved by every change
    \"*\" -> V  :affects-all          a move of V moves every subject
  Any other edge touching \"*\" is refused; graph/impact still treats every
  edge to \"*\" it is handed as always moved.

  :on is :interface or :body. An :on :body edge carries any move of its
  target; an :on :interface edge carries an interface move only. For test
  selection every edge is :on :body: a test runs the bodies of what it calls.

  A graph is plain data with :format-version, so another tool in another
  language can write it to a file and this side reads it back. Selection
  reads the edges of both revisions as a union.

  An optional :bounds maps a module (string) to a vector of modules (strings):
  a test subject whose :module is the key can run code of these modules only.
  A module that is not a key has no bound; a graph without :bounds means what
  it meant before bounds existed."
  (:require [clojure.edn :as edn]
            [malli.core :as m]
            [murmuration.subject :as subject]))

(def format-version 1)

(def edge-kinds
  [:uses :requires :implements :names-at-run-time :reads-resource :affects-all])

(defn- star-edge-ok?
  "The two star forms and no other: V -> \"*\" is :names-at-run-time (V is
  moved by every change); \"*\" -> V is :affects-all (a move of V moves every
  subject). No edge has \"*\" at both ends."
  [{:keys [from to kind]}]
  (cond
    (and (= "*" from) (= "*" to)) false
    (= "*" from) (and (= :affects-all kind) (not= "*" to))
    (= "*" to) (and (= :names-at-run-time kind) (not= "*" from))
    (= :affects-all kind) false
    :else true))

(def Edge
  [:and
   [:map
    [:from :string]
    [:to :string]
    [:kind (into [:enum] edge-kinds)]
    [:on [:enum :interface :body]]
    [:source [:enum :analysis :declared :runtime]]
    [:confidence {:optional true} [:enum :seen :inferred :unresolved]]]
   [:fn {:error/message "star edges: \"*\" -> V is :affects-all; V -> \"*\" is :names-at-run-time; no other edge touches \"*\" and :affects-all is only \"*\" -> V"}
    star-edge-ok?]])

(def SubjectDelta
  [:map
   [:id :string]
   [:old-interface {:optional true} [:maybe :string]]
   [:new-interface {:optional true} [:maybe :string]]
   [:old-body {:optional true} [:maybe :string]]
   [:new-body {:optional true} [:maybe :string]]])

(def Change
  [:map
   [:rev :int]
   [:deltas [:vector SubjectDelta]]
   [:affects-all? {:optional true} :boolean]])

(def Graph
  [:map
   [:format-version [:= format-version]]
   [:lang :string]
   [:subjects [:vector subject/Subject]]
   [:edges [:vector Edge]]
   [:tests {:optional true} [:vector :string]]
   [:affects-all? {:optional true} :boolean]
   [:unresolved {:optional true} [:vector :string]]
   [:uncertain {:optional true} [:map-of :string [:vector :string]]]
   [:bounds {:optional true} [:map-of :string [:vector :string]]]
   [:source-tool {:optional true} [:maybe :map]]])

(defn edge
  "Build an edge. :on defaults to :body, :source to :analysis."
  ([from to kind] (edge from to kind :body))
  ([from to kind on]
   (cond-> {:from from :to to :kind kind :on on :source :analysis}
     (contains? (set edge-kinds) kind) (assoc :confidence :seen))))

(defn implements-edges
  "A dispatch point and its implementation reach each other: two edges, one
  :from the caller/implementation into the other, so a walk stays in one
  direction."
  ([a b] (implements-edges a b :body))
  ([a b on]
   [(edge a b :implements on) (edge b a :implements on)]))

(defn unresolved-edge
  "A lookup that could not be resolved: V is moved by every change."
  [v]
  (assoc (edge v "*" :names-at-run-time) :confidence :unresolved))

(defn affects-all-edge
  "\"*\" -> V :affects-all: a move of V moves every subject."
  ([v] (affects-all-edge v :body))
  ([v on]
   (assoc (edge "*" v :affects-all on) :confidence :inferred)))

(defn graph
  "Assemble a graph map with :format-version. Accepts :lang :subjects :edges
  :tests :affects-all? :unresolved :uncertain :bounds :source-tool. :uncertain
  says why subjects have an edge to \"*\": subject id -> texts for a person."
  [{:keys [lang subjects edges tests affects-all? unresolved uncertain bounds source-tool]}]
  (cond-> {:format-version format-version
           :lang lang
           :subjects (vec subjects)
           :edges (vec edges)
           :tests (vec tests)}
    (some? affects-all?) (assoc :affects-all? (boolean affects-all?))
    (some? unresolved) (assoc :unresolved (vec unresolved))
    (some? uncertain) (assoc :uncertain (into {} (map (fn [[id whys]] [id (vec whys)])) uncertain))
    (some? bounds) (assoc :bounds (into {} (map (fn [[m ms]] [m (vec ms)])) bounds))
    (some? source-tool) (assoc :source-tool source-tool)))

(defn valid-graph? [g]
  (m/validate Graph g))

(defn to-edn
  "Write a graph as plain EDN text (a file a tool in another language can
  also produce or read)."
  [g]
  (pr-str g))

(defn from-edn
  "Read a graph from EDN text with clojure.edn (no code evaluation).
  Throws on an unsupported :format-version or a shape that is not a Graph."
  [s]
  (let [g (edn/read-string s)]
    (when-not (= format-version (:format-version g))
      (throw (ex-info "unsupported graph format-version"
                      {:format-version (:format-version g)
                       :supported format-version})))
    (when-not (valid-graph? g)
      (throw (ex-info "invalid graph shape" {:errors (m/explain Graph g)})))
    g))

(defn union-edges
  "Edges of both revisions as a union, declared edges first."
  [& graphs]
  (vec (distinct (mapcat :edges graphs))))

(defn test-ids
  "Test subjects a graph declares: its :tests vector and every subject of
  kind :test."
  [g]
  (vec (distinct (concat (:tests g)
                         (for [s (:subjects g) :when (= :test (:kind s))]
                           (:id s))))))

(defn affects-all?
  "True when the whole domain is unresolved: the graph's :affects-all? mark
  or its :unresolved list (an unanalysed file, runner or tool configuration,
  the JDK). An :affects-all edge is NOT this: it is a trigger (\"*\" -> V) or
  an always-moved subject (V -> \"*\"), both resolved by the selector."
  [g]
  (boolean
   (or (:affects-all? g)
       (seq (:unresolved g)))))
