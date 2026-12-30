(ns murmuration.adapter.cljs-node
  "ClojureScript test namespaces on Node.js: the :run-tests of the ClojureScript
  dialect. The compiler is the project's own, from the classpath murmuration was
  started with, so this namespace requires none."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [murmuration.adapter.program :as program])
  (:import (clojure.lang Compiler DynamicClassLoader RT)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- main-text
  "A namespace that runs the tests with cljs.test, prints `mark` with the number
  of failures and errors, and sets the exit code."
  [mark names]
  (str "(ns murmuration.generated.main\n"
       "  (:require [cljs.test :as t] " (str/join " " (map #(str "[" % "]") names)) "))\n"
       "(defmethod t/report [::t/default :end-run-tests] [m]\n"
       "  (let [bad (+ (:fail m) (:error m))]\n"
       "    (println)\n"
       "    (println \"" mark "\" bad)\n"
       "    (when (pos? bad) (set! (.-exitCode js/process) 1))))\n"
       "(defn -main []\n"
       "  (t/run-tests " (str/join " " (map #(str "'" %) names)) "))\n"
       "(set! *main-cli-fn* -main)\n"))

(defn- with-directories
  "Call `f` where `dirs` are on the classpath, for the compiler as for the macro
  namespaces it loads."
  [dirs f]
  (let [thread (Thread/currentThread)
        before (.getContextClassLoader thread)
        loader (DynamicClassLoader. (RT/baseLoader))]
    (doseq [dir dirs] (.addURL loader (.toURL (.toURI (.getCanonicalFile (io/file dir))))))
    (.setContextClassLoader thread loader)
    (try (with-bindings {Compiler/LOADER loader} (f))
         (finally (.setContextClassLoader thread before)))))

(defn- compile! [dir main]
  (let [build (try (requiring-resolve 'cljs.build.api/build)
                   (catch java.io.FileNotFoundException e
                     (throw (ex-info "murmuration: no ClojureScript compiler on the classpath: add org.clojure/clojurescript to the test alias" {} e))))
        script (str (io/file dir "main.js"))]
    (build (str main) {:main "murmuration.generated.main" :target :nodejs :optimizations :none
                       :output-dir (str (io/file dir "out")) :output-to script})
    ;; the script looks for its output below the working directory, which is the
    ;; project's here, and the output has an absolute path
    (spit script (str/replace (slurp script) "path.resolve(\".\")" "\"/\""))
    script))

(defn- macros-only?
  "Is this a namespace of Clojure alone? It holds macros and no test that
  ClojureScript could run."
  [root ns-name]
  (let [file (:file (meta ns-name))]
    (and (str/ends-with? file ".clj")
         (not-any? #(.isFile (io/file root (str file %))) ["s" "c"]))))

(defn- run-on-node [{:keys [root settings names]}]
  (let [dir (.toFile (Files/createTempDirectory "murmuration-cljs" (make-array FileAttribute 0)))
        main (io/file dir "src" "murmuration" "generated" "main.cljs")
        mark (program/mark)]
    (try
      (io/make-parents main)
      (spit main (main-text mark names))
      (let [script (with-directories (cons (io/file dir "src")
                                           (map #(io/file root %) (concat (:paths settings) (:test-paths settings))))
                     #(compile! dir main))
            {:keys [exit marked]}
            (program/verdict {:root root :mark mark :argv ["node" script]
                              :env {"NODE_PATH" (str (io/file (.getCanonicalFile (io/file root)) "node_modules"))}})]
        (and (zero? exit) (= ["0"] marked)))
      (finally
        (doseq [x (reverse (file-seq dir))] (io/delete-file x true))))))

(defn run-tests
  "Compile the namespaces and run them on Node.js, in the project's directory."
  [{:keys [root names] :as seam}]
  (let [tests (remove (partial macros-only? root) names)
        ok? (or (empty? tests) (run-on-node (assoc seam :names tests)))]
    {:ok? ok? :ran (when ok? names)}))
