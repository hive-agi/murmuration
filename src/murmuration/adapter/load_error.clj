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

(defn- place
  "The file and line that the compiler names for `t`, or nil."
  [t]
  (when-let [{:clojure.error/keys [source line]}
             (last (filter :clojure.error/source (map ex-data (chain t))))]
    (str source (when line (str ":" line)))))

(defn text
  "The message of `t` on one line, with that of what it wraps: the compiler's own
  exception only says where."
  [t]
  (let [message #(str/trim (str/replace (or (ex-message %) (str %)) #"\s+" " "))
        root (last (chain t))
        [outer inner] (map message [t root])]
    (if (str/includes? outer inner) outer (str outer " " inner))))

(defn cause
  "The cause when `t`, thrown while test namespaces were loaded, says that a
  namespace or a class is not on the classpath; else nil, also when a test had
  begun to run."
  [t]
  (let [root (last (chain t))
        text (str (ex-message root))
        missing (condp instance? root
                  java.io.FileNotFoundException
                  (when-let [[_ path] (re-find #"^Could not locate (\S+)__init\.class, .* on classpath\." text)]
                    (str "the namespace " (-> path (str/replace "/" ".") (str/replace "_" "-"))))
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
