(ns murmuration.adapter.dialects
  "The dialects of Clojure that murmuration knows by name. Each is a
  murmuration.dialect, a value: what differs between them is said here and
  nowhere else. A dialect that is not here needs no change here; a project can
  bring its own, see murmuration.adapter.dialect-project."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.clojure-project :as clojure-project]
            [murmuration.adapter.dialect-runners :as runners]
            [murmuration.adapter.program :as program])
  (:import (java.util StringTokenizer)))

;; ---------------------------------------------------------------- layouts

(def ^:private usual {:paths ["src"] :test-paths ["test"]})

(defn- parts
  "The parts of `text` between the characters of `delimiters`."
  [text delimiters]
  (enumeration-seq (StringTokenizer. text delimiters)))

(defn- said
  "The content of the first of `files` that the project in `root` has, or nil."
  [root & files]
  (when-let [f (first (filter #(.isFile %) (map #(io/file root %) files)))]
    ;; the Clojure reader without its eval: a bb.edn holds code in its tasks
    (binding [*read-eval* false] (read-string (slurp f)))))

(defn- directories-of
  "`paths` as a layout: a directory whose name begins with test holds tests, and
  the usual ones stand in for what is missing."
  [paths]
  (let [test? #(str/starts-with? (last (parts % "/")) "test")
        paths (filter string? paths)]
    {:paths (vec (or (seq (remove test? paths)) (:paths usual)))
     :test-paths (vec (or (seq (filter test? paths)) (:test-paths usual)))}))

(defn- deps-layout
  "The :paths of the first of `files` that is there, and the :extra-paths of the
  aliases of the test run, [:test] unless murmuration.edn has :aliases."
  [& files]
  (fn [root edn]
    (let [deps (apply said root files)
          aliases (vec (or (:aliases edn) (when (get-in deps [:aliases :test]) [:test])))
          extra (filter string? (mapcat #(get-in deps [:aliases % :extra-paths]) aliases))]
      {:paths (vec (or (seq (filter string? (:paths deps))) (:paths usual)))
       :test-paths (vec (or (seq (distinct extra)) (:test-paths usual)))
       :aliases aliases})))

(defn- babashka-layout [root _edn]
  (directories-of (:paths (said root "bb.edn"))))

(defn- clojurescript-layout [root edn]
  (if (.isFile (io/file root "deps.edn"))
    ((deps-layout "deps.edn") root edn)
    (directories-of (:source-paths (said root "shadow-cljs.edn")))))

(defn- clojurust-layout [root _edn]
  (merge usual (select-keys (said root "cljrs.edn") [:paths :test-paths])))

(defn- clojure-elisp-layout [_root edn]
  (assoc usual :load-path (vec (:load-path edn))))

(def ^:private deps-unchanged?
  "A deps.edn that says the same to a run with the aliases of the settings."
  (:unchanged? clojure-project/adapter))

;; ---------------------------------------------------------------- classpaths

(defn- below [root entries]
  (map #(if (.isAbsolute (io/file %)) % (str (io/file root %))) entries))

(defn- babashka-classpath [{:keys [root]}]
  (when (:deps (said root "bb.edn"))
    (below root (parts (program/output root ["bb" "print-deps" "--format" "classpath"]) ":\r\n"))))

(defn- python-path [{:keys [root]}]
  (below root (parts (program/output root ["basilisp" "run" "-c"
                                           "(import sys) (doseq [p (.-path sys)] (println p))"])
                     "\r\n")))

;; ---------------------------------------------------------------- dialects

(def babashka
  {:id :bb
   :project-file "bb.edn"
   :syntax {".bb" [#{:bb :clj}] ".clj" [#{:bb :clj}] ".cljc" [#{:bb :clj}]}
   :names {:uncertain '#{babashka.fs babashka.process babashka.classpath babashka.deps
                         babashka.tasks babashka.pods clojure.java.shell}}
   :layout babashka-layout
   :classpath babashka-classpath
   :run-tests runners/babashka})

(def clojure-wasm
  {:id :cljw
   :syntax {".cljw" [#{:cljw :clj}] ".clj" [#{:cljw :clj}] ".cljc" [#{:cljw :clj}]}
   :names {:uncertain '#{clojure.java.shell}}
   :layout (deps-layout "deps.edn")
   :unchanged? deps-unchanged?
   :run-tests runners/clojure-wasm})

(def clojurescript
  "A .cljc file is read for Clojure too, and .clj files are read at all: they may
  hold the macros. Only a .cljc file can have conditionals."
  {:id :cljs
   :syntax {".cljs" [#{}] ".cljc" [#{:cljs} #{:clj}] ".clj" [#{}]}
   :names {:uncertain '#{js/require js/eval shadow.resource
                         "fs" "node:fs" "fs/promises" "node:fs/promises"
                         "child_process" "node:child_process"}}
   :layout clojurescript-layout
   :unchanged? deps-unchanged?
   ;; required when a test runs: a plan needs no compiler
   :run-tests (fn [seam] ((requiring-resolve 'murmuration.adapter.cljs-node/run-tests) seam))})

(def basilisp
  "Its reader has more features than :lpy, one for each version of Python and
  one for the operating system. A test under such a branch is always selected."
  {:id :lpy
   :syntax {".lpy" [#{:lpy}] ".cljc" [#{:lpy}]}
   :names {:imports :modules
           :uncertain '#{os io pathlib shutil glob subprocess importlib runpy tempfile
                         basilisp.io basilisp.shell basilisp.process}
           :known (into #{} (map #(symbol "python" (str %)))
                        '[abs all any bool bytes callable chr dict divmod enumerate filter float
                          format frozenset hash hex id int isinstance issubclass iter len list map
                          max min next oct ord pow range repr reversed round set slice sorted str
                          sum tuple type zip
                          Exception ValueError TypeError KeyError IndexError AttributeError
                          RuntimeError ZeroDivisionError ArithmeticError LookupError])}
   :layout (assoc usual :caches ["__pycache__"])
   :classpath python-path
   :run-tests runners/basilisp})

(def clojurust
  "Its documents name the feature :rust. Its reader takes :cljrs as well."
  {:id :cljrs
   :project-file "cljrs.edn"
   :syntax {".cljrs" [#{:rust :cljrs}] ".cljc" [#{:rust :cljrs}]}
   :layout clojurust-layout
   :run-tests runners/clojurust})

(def clojure-elisp
  "Its reader has no conditionals. A name that neither the project nor the list
  here has may be any function of Emacs, so a test that uses one is always
  selected."
  {:id :cljel
   :syntax {".cljel" [#{}]}
   :names {:defines '#{ert-deftest}
           :known '#{should should-not should-error
                     car cdr cadr cddr caar nthcdr elt length append nreverse
                     equal eq eql null consp listp stringp numberp integerp symbolp functionp
                     hash-table-p zerop natnump
                     concat substring string-prefix-p string-suffix-p string-join string-trim
                     string-empty-p string= string-to-number number-to-string upcase downcase
                     make-hash-table gethash puthash remhash maphash hash-table-count
                     plist-get plist-put alist-get assq memq member
                     mapcar mapconcat funcall setq progn prog1 lambda
                     symbol-name signal user-error}}
   :layout clojure-elisp-layout
   :run-tests runners/clojure-elisp})

(def jank
  "The program that is there today. It knows its old name only."
  {:id :jank
   :syntax {".jank" [#{:jank}] ".cljc" [#{:jank}]}
   :layout usual
   :run-tests (runners/clojure-native "jank")})

(def clojure-native
  "The new name of jank. The old extension and the old feature stay for a while,
  and nothing says yet whether one reader has both, so a file is read for each."
  {:id :cljn
   :syntax {".cljn" [#{:cljn} #{:jank}] ".jank" [#{:cljn} #{:jank}] ".cljc" [#{:cljn} #{:jank}]}
   :layout usual
   :run-tests (runners/clojure-native "cljn")})

(def clojure-clr
  "Its reader allows no conditionals in a .clj file."
  {:id :cljr
   :project-file "deps-clr.edn"
   :syntax {".cljr" [#{:cljr}] ".cljc" [#{:cljr}] ".clj" [#{}]}
   :names {:uncertain '#{System.IO System.Diagnostics.Process System.Reflection
                         clojure.clr.io clojure.clr.shell}}
   :layout (deps-layout "deps-clr.edn" "deps.edn")
   :run-tests runners/clojure-clr})

(def clojure-dart
  "Its macros run on the JVM, with features of their own."
  {:id :cljd
   :syntax {".cljd" [#{:cljd} #{:cljd :clj :cljd/clj-host}]
            ".cljc" [#{:cljd} #{:cljd :clj :cljd/clj-host}]}
   :names {:uncertain '#{"dart:io" "dart:isolate" "dart:mirrors"}}
   :layout (fn [root edn]
             ;; the compiled tests stand below the test directory
             (assoc ((deps-layout "deps.edn") root edn) :caches ["cljd-out"]))
   :unchanged? deps-unchanged?
   :run-tests runners/clojure-dart})

(def all
  "The :language of a murmuration.edn -> the dialect."
  (into {} (map (juxt :id identity))
        [babashka clojure-wasm clojurescript basilisp clojurust clojure-elisp
         jank clojure-native clojure-clr clojure-dart]))
