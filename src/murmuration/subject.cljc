(ns murmuration.subject
  "A subject is any unit a change can move. The core names no programming
  language: kinds are neutral (a module is a namespace, package or file of
  code; a definition is a function, class or type; a dispatch is a
  multimethod, protocol, interface or trait; tests, files and resources).

  A subject carries :lang. Its id is \"<lang>:<module>/<name>\" for a named
  unit inside a module, \"<lang>:<module>\" when the unit is the module
  itself, and \"file:<path>\" for a file subject; a resource is
  \"resource:<path>\".

  Hashing is exact: the core hashes the text it is given, byte for byte.
  Canonicalization, which knows a language, belongs to an adapter.

  Pure cljc: this namespace performs no effect."
  (:require [malli.core :as m]
            #?(:cljs [goog.crypt :as gc])))

(def kinds
  "Neutral subject kinds."
  [:module :definition :dispatch :test :file :resource])

(def Subject
  [:map
   [:id :string]
   [:kind (into [:enum] kinds)]
   [:lang :string]
   [:module {:optional true} [:maybe :string]]
   [:name {:optional true} [:maybe :string]]
   [:file {:optional true} [:maybe :string]]
   [:interface-hash :string]
   [:body-hash :string]
   [:fanout {:optional true} :boolean]])

(defn- sha256 [s]
  #?(:clj
     (let [md (java.security.MessageDigest/getInstance "SHA-256")]
       (apply str
              (map #(format "%02x" (bit-and % 0xff))
                   (.digest md (.getBytes (str s) "UTF-8")))))
     :cljs
     (let [bytes (gc/stringToUtf8ByteArray (str s))
           digest (gc/sha256 bytes)]
       (apply str (map #(let [h (.toString (bit-or % 256) 16)]
                          (subs h 1))
                       digest)))))

(defn id
  "Subject id of a named unit in a module: \"<lang>:<module>/<name>\", or
  \"<lang>:<module>\" when there is no name."
  ([lang module] (str lang ":" module))
  ([lang module name] (str lang ":" module "/" name)))

(defn file-id
  "Subject id of a file subject: \"file:<path>\"."
  [path]
  (str "file:" path))

(defn resource-id
  "Subject id of a resource subject: \"resource:<path>\"."
  [path]
  (str "resource:" path))

(defn interface-hash
  "Hash of the interface text exactly as given: \"i:<hex>\"."
  [text]
  (str "i:" (sha256 (or text ""))))

(defn body-hash
  "Hash of the body text exactly as given: \"b:<hex>\"."
  [text]
  (str "b:" (sha256 (or text ""))))

(defn make
  "Build a subject from its parts. :interface and :body are hashed exactly
  as given; the texts themselves are not kept."
  [{:keys [id kind lang module name interface body file fanout]}]
  (when-not (contains? (set kinds) kind)
    (throw (ex-info "unknown subject kind" {:kind kind :kinds kinds})))
  (when-not (string? id)
    (throw (ex-info "subject needs a string :id" {:id id})))
  (when-not (string? lang)
    (throw (ex-info "subject needs a string :lang" {:lang lang})))
  (cond-> {:id id
           :kind kind
           :lang lang
           :interface-hash (interface-hash interface)
           :body-hash (body-hash body)}
    module (assoc :module module)
    name (assoc :name name)
    file (assoc :file file)
    (some? fanout) (assoc :fanout (boolean fanout))))

(defn valid? [s]
  (m/validate Subject s))

(defn kind? [s k] (= k (:kind s)))
(defn test? [s] (= :test (:kind s)))
