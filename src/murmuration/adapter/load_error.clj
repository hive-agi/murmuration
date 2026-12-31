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
  exception only says where, and the one of a class that is not found holds only
  its name."
  [t]
  (reduce (fn [said message] (if (str/includes? said message) said (str said " " message)))
          (map #(str/trim (str/replace (if (instance? ClassNotFoundException %) (str %) (or (ex-message %) (str %)))
                                       #"\s+" " "))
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

(defn- defined-by?
  "Can the namespace `lib` define the class `class-name`? Not one of a deeper
  package, nor what is the name of another namespace on the classpath."
  [lib class-name]
  (let [prefix (str (munge (str lib)) ".")
        path (str/replace (munge class-name) "." "/")]
    (and (str/starts-with? class-name prefix)
         (not (str/includes? (subs class-name (count prefix)) "."))
         (not-any? #(.getResource (clojure.lang.RT/baseLoader) (str path %)) [".clj" ".cljc"]))))

(defn- wants?
  "Does `t` say that the namespace `lib`, or a class that it defines, is not
  there? Clojure says it in another way for :as, for :refer, and for a name such
  as lib/f, which it then takes for a class."
  [t lib]
  (when t
    (let [root (last (chain t))
          message (str (ex-message root))]
      (if (instance? ClassNotFoundException root)
        (or (= message (str lib)) (defined-by? lib message))
        (contains? #{(str "namespace '" lib "' not found") (str "No namespace: " lib)} message)))))

(defn- path-of
  "What clojure.core/load is given for the file of the namespace `lib`."
  [lib]
  (str "/" (-> (str lib) (str/replace "-" "_") (str/replace "." "/"))))

(defn- from-root
  "`path`, given to clojure.core/load, from the root of the classpath: without a
  leading / it is looked for beside the file of the current namespace."
  [path]
  (if (str/starts-with? path "/")
    path
    (let [current (path-of (ns-name *ns*))]
      (str (subs current 0 (inc (str/last-index-of current "/"))) path))))

(defn watched
  "`load-path`, a clojure.core/load, made to keep in the atom `errors` the error
  with which the last load of each path, from the root, ended."
  [load-path errors]
  (fn [& paths]
    (doseq [path paths :let [file (from-root path)]]
      (try
        (load-path path)
        (swap! errors dissoc file)
        (catch Throwable t
          (swap! errors assoc file t)
          (throw t))))))

(defn error-of
  "The error in `errors`, what `watched` kept, of the file of the namespace `lib`,
  or nil."
  [errors lib]
  (get errors (path-of lib)))

(defn watch-loads
  "Call `f`: [what it returned, a function of a namespace name to the error with
  which the last load of its file ended while `f` ran, or nil]. Clojure itself
  counts a namespace as loaded from its ns form on, and keeps it after an error
  when it was there before, as :as-alias makes it."
  [f]
  (let [errors (atom {})]
    (with-redefs [load (watched load errors)]
      [(f) #(error-of @errors %)])))

(defn- require-each
  "Require `names`, one after the other: {:thrown {name error} :first-errors
  {lib error}}, the errors of those that threw, and of the libs that failed for
  the first time meanwhile."
  [names]
  (loop [[n & more] names, before (not-there), found {:thrown {} :first-errors {}}]
    (if (nil? n)
      found
      (let [thrown (try (require n)
                        (when-not (find-ns n) (ex-info (str "namespace '" n "' not found") {}))
                        (catch Throwable t t))
            now (not-there)
            earlier (some (fn [[lib error]] (when (wants? thrown lib) error)) (:first-errors found))]
        (recur more now
               (cond-> (update found :first-errors into
                               (for [lib now
                                     :when (and (not (before lib)) thrown (from-file-of? lib thrown))]
                                 [lib thrown]))
                 thrown (assoc-in [:thrown n] (or earlier thrown))))))))

(defn load-all
  "Require `names`, one after the other: [name error] of those that did not load,
  in that order. A namespace whose body failed is not loaded again, so what fails
  later for want of it gets the error of that first time, when that one is known:
  a test namespace may have caught it. One of `names` whose own load did not come
  to its end is among them, also when nothing was thrown here."
  [names]
  (let [[{:keys [thrown first-errors]} load-error] (watch-loads #(require-each names))]
    (vec (for [n names
               :let [error (or (thrown n)
                               (when-let [found (load-error n)]
                                 (or (some (fn [[lib error]] (when (wants? found lib) error)) first-errors)
                                     found)))]
               :when error]
           [n error]))))

(defn- compiler-threw
  "What the compiler itself met: the exception inside its own ones, or nil when
  code of the project, such as a macro, threw another one around it."
  [t]
  (let [[found & deeper] (drop-while #(instance? clojure.lang.Compiler$CompilerException %) (chain t))]
    (when (or (empty? deeper)
              ;; Java puts the class loader's exception inside this one
              (and (instance? NoClassDefFoundError found)
                   (instance? ClassNotFoundException (last deeper))))
      found)))

(defn- what-is-missing
  "[kind name] of the namespace or the class that is not on the classpath when
  `root` says so, or nil."
  [root]
  (let [text (str (some-> root ex-message))]
    (condp instance? root
      java.io.FileNotFoundException
      (when-let [[_ path] (re-find #"^Could not locate (\S+)__init\.class, .* on classpath\." text)]
        ["namespace" (str/replace path "/" ".")])
      ClassNotFoundException
      (when (seq text) ["class" text])
      ;; any other text is of a class that is there and cannot be used
      NoClassDefFoundError
      (when (re-find #"^[^\s:]+$" text) ["class" (str/replace text "/" ".")])
      nil)))

(defn cause
  "The cause when `t`, thrown while test namespaces were loaded, says that a
  namespace or a class is not on the classpath; else nil, also when a test had
  begun to run, and for a name for which `own?` is true, asked with - for _: no
  library has it."
  [t own?]
  (let [root (compiler-threw t)
        [kind nm] (what-is-missing root)
        ns-name (some-> nm (str/replace "_" "-"))]
    (when (and kind (not (own? ns-name)) (not (while-testing? t)))
      (let [at (place t)]
        {:category :dependency-missing
         :missing (str "the " kind " " (if (= "class" kind) nm ns-name) " is not on the classpath")
         :todo (str "add the library that has it to the aliases of the test run, or correct the name"
                    (when at (str " in " at)))
         :said (if (= "class" kind) (str root) (ex-message root))}))))
