(ns murmuration.language
  "What murmuration.run needs to know about a language: a map of functions. The
  Clojure adapter, the Go adapter and the adapter of every dialect keep this one
  specification, so the run asks none of them who it is.

    :settings       of the project directory and the content of murmuration.edn:
                    where the source and the tests are, and what else the
                    adapter wants to be given back as :settings
    :dirs           of the settings: the directories the graph covers
    :prepare        of {:root :settings :classpath :dir}: what both states of
                    the project are analysed with; :dir may be written to
    :analyze        of {:root :settings :context :old?}: the graph of a checkout
    :source?        of a path: is it a source file of the graph?
    :unchanged?     of the project directory, a revision, the settings and a
                    changed path: does the file say the same to a test run?
    :test-name      of a test subject: the name that :run-tests is given
    :run-tests      of {:root :settings :names :plan}: true, or a map whose :ok?
                    is true, when every one of them ran and passed

  Optional:
    :language       the name of the language in a plan, :clojure when absent
    :ignored-input? of the project directory, the settings and a path that git
                    ignores: can a test read it?
    :build-input?, :analysed?, :outside-build?, :compile, :state, :test-parts,
    :only-compiled? for a language with a build of its own; see
                    murmuration.adapter.go-project"
  (:require [malli.core :as m]
            [malli.error :as me]))

(def Function
  [:fn {:error/message "should be a function"} (fn [x] (or (fn? x) (var? x)))])

(def Adapter
  [:map
   [:settings Function]
   [:dirs Function]
   [:prepare Function]
   [:analyze Function]
   [:source? Function]
   [:unchanged? Function]
   [:test-name Function]
   [:run-tests Function]
   [:language {:optional true} :keyword]
   [:ignored-input? {:optional true} Function]
   [:build-input? {:optional true} Function]
   [:analysed? {:optional true} Function]
   [:outside-build? {:optional true} Function]
   [:compile {:optional true} Function]
   [:state {:optional true} Function]
   [:test-parts {:optional true} Function]
   [:only-compiled? {:optional true} Function]])

(defn problems
  "What is wrong with `value` as a `schema`, as data to read, or nil."
  [schema value]
  (some-> (m/explain schema value) me/humanize))

(defn checked
  "`value`, or an exception whose one line says what is wrong with it. `what`
  names the value in that line."
  [schema what value]
  (if-let [found (problems schema value)]
    (throw (ex-info (str "murmuration: " what " does not keep its specification: " (pr-str found))
                    {:problems found}))
    value))
