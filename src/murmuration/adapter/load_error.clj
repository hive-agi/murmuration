(ns murmuration.adapter.load-error
  "Why a Clojure test namespace did not load: a namespace or a class that is not
  on the classpath is a missing dependency (a cause of murmuration.outcome), any
  other error is one of the project."
  (:require [clojure.string :as str]))

(defn- chain [t] (take-while some? (iterate ex-cause t)))

(defn- in-a-test-run
  "How many calls of clojure.test/test-ns the stack `trace` holds."
  [trace]
  (count (filter #(= "clojure.test$test_ns" (.getClassName ^StackTraceElement %)) trace)))

(defn- while-testing?
  "Was `t` thrown by a test or a fixture that already ran? Compared with the
  stack of the caller, which may itself be a test."
  [^Throwable t]
  (> (in-a-test-run (.getStackTrace t))
     (in-a-test-run (.getStackTrace (Thread/currentThread)))))

(defn- error-data
  "What the compiler says of the place where `t` was thrown, or nil."
  [t]
  (last (filter :clojure.error/source (map ex-data (chain t)))))

(defn- place
  "The file and line that the compiler names for `t`, or nil."
  [t]
  (when-let [{:clojure.error/keys [source line]} (error-data t)]
    (str source (when line (str ":" line)))))

(defn text
  "The messages of `t` and of what it wraps, on one line: the compiler's own
  exception only says where."
  [t]
  (reduce (fn [said message] (if (str/includes? said message) said (str said " " message)))
          (map #(str/trim (str/replace (or (ex-message %) (str %)) #"\s+" " "))
               (chain t))))

(defn- not-there
  "The libs that Clojure counts as loaded and that have no namespace: their body
  failed. Requiring one again does nothing."
  []
  (set (remove find-ns (loaded-libs))))

(defn- from-file-of?
  "Was `t` thrown by the file of the namespace `lib`: at a place in it, or below
  one of its forms, which may load another file?"
  [lib t]
  (let [class-name (munge (str lib))
        file (str/replace class-name "." "/")]
    (or (contains? #{(str file ".clj") (str file ".cljc")} (:clojure.error/source (error-data t)))
        (boolean (some #(str/starts-with? (.getClassName ^StackTraceElement %) (str class-name "$"))
                       (.getStackTrace ^Throwable (last (chain t))))))))

(defn- wants?
  "Does `t` say that the namespace `lib`, or a class that it defines, is not
  there? Clojure says it in another way for :as, for :refer, and for a name such
  as lib/f, which it then takes for a class."
  [t lib]
  (when t
    (let [root (last (chain t))
          message (str (ex-message root))]
      (if (instance? ClassNotFoundException root)
        (or (= message (str lib)) (str/starts-with? message (str (munge (str lib)) ".")))
        (contains? #{(str "namespace '" lib "' not found") (str "No namespace: " lib)} message)))))

(defn load-all
  "Require `names`, one after the other: [name error] of those that did not load,
  in that order. A namespace whose body failed is not loaded again, so what fails
  later for want of it gets the error of that first time, when that one is known:
  a test namespace may have caught it."
  [names]
  (loop [[n & more] names, before (not-there), first-errors {}, failed []]
    (if (nil? n)
      failed
      (let [thrown (try (require n)
                        (when-not (find-ns n) (ex-info (str "namespace '" n "' not found") {}))
                        (catch Throwable t t))
            error (or (some (fn [[lib error]] (when (wants? thrown lib) error)) first-errors)
                      thrown)
            now (not-there)]
        (recur more now
               (into first-errors (for [lib now
                                        :when (and (not (before lib)) thrown (from-file-of? lib thrown))]
                                    [lib thrown]))
               (cond-> failed error (conj [n error])))))))

(defn- compiler-threw
  "What the compiler itself met: the exception inside its own ones, or nil when
  code of the project, such as a macro, threw another one around it."
  [t]
  (let [[found & deeper] (drop-while #(instance? clojure.lang.Compiler$CompilerException %) (chain t))]
    (when (empty? deeper) found)))

(defn cause
  "The cause when `t`, thrown while test namespaces were loaded, says that a
  namespace or a class is not on the classpath; else nil, also when a test had
  begun to run, and for a namespace for which `own?` is true: no library has it."
  [t own?]
  (let [root (compiler-threw t)
        text (str (some-> root ex-message))
        missing (condp instance? root
                  java.io.FileNotFoundException
                  (when-let [[_ path] (re-find #"^Could not locate (\S+)__init\.class, .* on classpath\." text)]
                    (let [ns-name (-> path (str/replace "/" ".") (str/replace "_" "-"))]
                      (when-not (own? ns-name) (str "the namespace " ns-name))))
                  ClassNotFoundException
                  (when (seq text) (str "the class " text))
                  nil)]
    (when (and missing (not (while-testing? t)))
      (let [at (place t)]
        {:category :dependency-missing
         :missing (str missing " is not on the classpath")
         :todo (str "add the library that has it to the aliases of the test run, or correct the name"
                    (when at (str " in " at)))
         :said (if (instance? ClassNotFoundException root) (str root) text)}))))
