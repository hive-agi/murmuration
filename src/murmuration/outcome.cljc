(ns murmuration.outcome
  "How a run of the tests can end, as data, the same for every language.

    :green    every selected test ran and passed
    :failed   a test ran and failed, a selected test did not run for a reason
              that is not known here, or the project does not compile
    :not-run  the tests could not start or finish because something that they
              need is missing or does not fit; never green, never recorded

  What stopped a run that is :not-run is a cause:
    :category  a key of `categories`
    :missing   what is missing or does not fit
    :todo      what to do about it
    :said      the line of the tool that says so
    :what      optional, what did not happen; \"not run\" when absent"
  (:require [clojure.string :as str]))

(def exit-codes {:green 0 :failed 1 :not-run 2})

(def categories
  {:program-missing "a program is missing"
   :program-unfit "a program does not fit"
   :dependency-missing "a dependency of the project is missing"})

(defn- one-line [s]
  (str/trim (str/replace (str s) #"\s+" " ")))

(defn reason
  "The category and what is missing, on one line."
  [{:keys [category missing]}]
  (str (get categories category) ": " (one-line missing)))

(defn lines
  "At most three lines for `causes`: the first one, and how many more there are."
  [causes]
  (let [causes (distinct causes)
        others (dec (count (distinct (map (juxt :category :missing) causes))))
        {:keys [what todo said] :as cause} (first causes)]
    (when cause
      (cond-> [(str "murmuration: " (or what "not run") ", " (reason cause)
                    (when (pos? others) (str " (and " others " more)")))
               (str "  to do: " (one-line todo))]
        (seq said) (conj (str "  " (one-line said)))))))

(defn error
  "An exception for a cause that is found before any test could start."
  [cause]
  (ex-info (str/join "\n" (lines [cause])) {:not-run cause}))

(defn cause-in
  "The cause that the exception `t` or one it wraps carries, or nil."
  [t]
  (some (comp :not-run ex-data) (take-while some? (iterate ex-cause t))))

(defn of
  "The outcome of what a runner answered: a truth value, or a map with
  :outcome or :ok?."
  [result]
  (cond
    (not (map? result)) (if result :green :failed)
    (:outcome result) (:outcome result)
    (:ok? result) :green
    :else :failed))

(defn missing-program
  "The cause when `text` is what Java says about a program that is not there,
  else nil. `todo` is what to do, `label` what to call the program."
  ([text] (missing-program text nil nil))
  ([text label todo]
   (when-let [[line program] (re-find #"^Cannot run program \"([^\"]+)\".*\berror[=:] ?2\b.*" (str text))]
     {:category :program-missing
      :missing (or label program)
      :todo (or todo (str "install " program " and put it on the PATH"))
      :said line})))
