(ns murmuration.dialect
  "What a dialect of Clojure says about itself, so that murmuration can work
  with it. A dialect is a map. Each key is a specification of its own, and each
  part of murmuration reads only the one it needs. Nothing asks which dialect it
  has, so one that keeps these promises needs no change here.

    :id         a keyword, the name of the dialect in a plan
    :syntax     extension -> the feature sets its reader takes, one for each
                platform the file is read for, such as
                {\".bb\" [#{:bb :clj}] \".cljc\" [#{:bb :clj}]}. The first one is
                the platform the tests run on; a second one may be that of the
                macros. Name every platform the reader answers to: one that is
                left out is taken for a branch it skips. A file that has no
                conditionals has the empty set. Read by the analysis.
    :project-file optional: the file that only a project of this dialect has, so
                that no :language is needed. Read by murmuration.run, for the
                dialects that come with the library
    :names      optional. Read by the analysis.
                  :uncertain  vars (a.b/c), namespaces and host modules that
                              read files, start programs or evaluate code: what
                              uses one is moved by every change
                  :known      names of the host that the analysis cannot
                              resolve and that do none of this
                  :defines    macros of the host whose first argument is a new
                              name, such as ert-deftest
                  :imports    :modules when (:import ...) names modules of the
                              host and not classes
    :layout     where the source and the tests are: {:paths :test-paths
                :caches}, or a function of the project directory and the content
                of murmuration.edn that answers such a map. :caches are names of
                directories that the runtime itself writes. Read by the project
                adapter.
    :run-tests  optional: without it a project of the dialect has plans and no
                runs. The words of a command, in which :names and :files stand
                for the selected test namespaces and their files, and a vector
                such as [\"-n\" :name] is repeated for each namespace; it
                answers with its exit code. Or a function of {:root :settings :names
                :files} that answers {:ok? :ran}: did every test that ran pass,
                and the names of the namespaces that did run. Read by the
                project adapter.
    :classpath  optional function of {:root :settings :classpath}: the entries
                of the test run, for the dependencies that call back into the
                project. The entries it is given, which are used when there is
                no such function, are those murmuration was started with
    :unchanged? optional function of the project directory, the revision, the
                settings and a changed path: does the file say the same to a
                test run?

  murmuration.conformance tries a dialect on a small project."
  (:require [clojure.string :as str]
            [murmuration.language :as language]))

(defn- extension? [x]
  (and (string? x)
       (< 1 (count x))
       (str/starts-with? x ".")
       (not-any? #(str/includes? (subs x 1) %) ["." "/" " "])))

(def Syntax
  [:map-of {:min 1}
   [:fn {:error/message "should be an extension such as \".clj\""} extension?]
   [:vector {:min 1} [:set :keyword]]])

(def Name [:or :symbol [:string {:min 1}]])

(def Names
  [:map {:closed true}
   [:uncertain {:optional true} [:set Name]]
   [:known {:optional true} [:set Name]]
   [:defines {:optional true} [:set Name]]
   [:imports {:optional true} [:enum :classes :modules]]])

(defn- below-project? [path]
  (and (string? path)
       (not (str/blank? path))
       (not-any? #(str/includes? (str "/" path "/") %) ["//" "/./" "/../"])))

(def Directory
  [:fn {:error/message "should be a directory below the project, such as \"src\""}
   below-project?])

(def Directories
  [:map
   [:paths [:sequential Directory]]
   [:test-paths [:sequential {:min 1} Directory]]
   [:caches {:optional true} [:sequential :string]]])

(def Command
  [:vector {:min 1}
   [:or :string [:enum :names :files] [:vector {:min 1} [:or :string [:= :name]]]]])

(defn words
  "The words of `command` for the test namespaces `names` in `files`."
  [command names files]
  (vec (mapcat (fn [part]
                 (cond
                   (= :names part) names
                   (= :files part) files
                   (vector? part) (for [n names, word part] (if (= :name word) n word))
                   :else [part]))
               command)))

(def Dialect
  [:map {:closed true}
   [:id :keyword]
   [:syntax Syntax]
   [:project-file {:optional true} [:string {:min 1}]]
   [:names {:optional true} Names]
   [:layout [:or Directories language/Function]]
   [:run-tests {:optional true} [:or Command language/Function]]
   [:classpath {:optional true} language/Function]
   [:unchanged? {:optional true} language/Function]])

(defn extension
  "The extension of `path` that `syntax` knows, or nil."
  [syntax path]
  (first (filter #(str/ends-with? path %) (keys syntax))))

(defn source?
  "Is `path` a source file for `syntax`?"
  [syntax path]
  (some? (extension syntax path)))

(defn uncertain?
  "A predicate on a name as text, \"a.b/c\" for a var and \"a.b\" for a namespace
  or a module of the host: is it one of the :uncertain names, or a var of one?"
  [{:keys [uncertain]}]
  (let [names (into #{} (map str) uncertain)]
    (fn [text]
      (boolean
       (or (contains? names text)
           ;; the last slash: a module of the host may have one in its name
           (when-let [i (str/last-index-of text "/")]
             (contains? names (subs text 0 i))))))))

(defn known?
  "A predicate on a name as text and the head of the form it is the first
  argument of, or nil: does the dialect vouch for the name? It does for one of
  its own, and for one that a macro of the host defines there."
  [{:keys [known defines]}]
  (let [macros (into #{} (map str) defines)
        names (into macros (map str) known)]
    (fn [text head]
      (or (contains? names text) (contains? macros head)))))
