(ns murmuration.adapter.go-modules
  "What go.mod and go.work say about modules: the local directories they name,
  the go.work file that applies, and which modules are the project's own."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- strip-comment
  "Drop a // comment from `line`, outside double quotes."
  [line]
  (let [sb (StringBuilder.)]
    (loop [i 0 in-q false]
      (when (< i (count line))
        (let [c (.charAt ^String line i)]
          (if in-q
            (do (.append sb c)
                (if (= c \") (recur (inc i) false) (recur (inc i) true)))
            (cond
              (and (= c \/) (< (inc i) (count line)) (= \/ (.charAt ^String line (inc i)))) nil
              (= c \") (do (.append sb c) (recur (inc i) true))
              :else (do (.append sb c) (recur (inc i) false)))))))
    (.toString sb)))

(defn- tokens
  "Whitespace-separated tokens of `s`; a double-quoted token stays one token
  with its quotes removed."
  [s]
  (let [m (re-matcher #"\"([^\"]*)\"|(\S+)" s)]
    (loop [acc []]
      (if (.find m)
        (recur (conj acc (if (.group m 1) (.group m 1) (.group m 2))))
        acc))))

(defn lines-of
  "The non-blank lines of `file` with comments dropped, or nil when absent."
  [^java.io.File file]
  (when (and file (.isFile file))
    (->> (str/split-lines (slurp file))
         (map strip-comment)
         (remove str/blank?)
         vec)))

(defn- directives
  "The tokens after `verb` of every line of that directive, single or grouped,
  one vector for each line."
  [verb lines]
  (loop [[line & more] lines in-block? false acc []]
    (if (nil? line)
      acc
      (let [ts (tokens line)
            open (str verb "(")]
        (cond
          (and in-block? (= ")" (first ts))) (recur more false acc)
          in-block? (recur more true (conj acc ts))
          (or (= open (first ts)) (= [verb "("] (take 2 ts))) (recur more true acc)
          (= verb (first ts)) (recur more false (conj acc (vec (rest ts))))
          :else (recur more false acc))))))

(defn- replacements
  "[module target] of every replace line of a go.mod or go.work whose target has
  no version after it: a local directory."
  [lines]
  (for [ts (directives "replace" lines)
        :let [i (.indexOf ^java.util.List ts "=>")]
        :when (and (pos? i) (= (+ i 2) (count ts)))]
    [(first ts) (peek ts)]))

(defn replace-targets
  "The target of every replace line that names a local directory."
  [lines]
  (mapv second (replacements lines)))

(defn use-dirs
  "The directories of every use directive of a go.work file."
  [lines]
  (into [] cat (directives "use" lines)))

(defn local-path?
  "A replace or use target that names a local directory: rooted or dot-prefixed."
  [t]
  (boolean
   (and (string? t)
        (or (str/starts-with? t ".") (str/starts-with? t "/") (str/starts-with? t "\\")
            (re-find #"^[A-Za-z]:[\\/]" t)))))

(defn resolved
  "The file that `path`, absolute or relative to `base`, names."
  ^java.io.File [base path]
  (let [f (io/file path)]
    (if (.isAbsolute f) f (io/file base path))))

(defn go-work-file
  "The go.work file that applies to `root`, or nil. GOWORK=off means none;
  GOWORK=<path> names one; otherwise the go command walks up from `root`
  itself to the file system root and the first go.work found applies."
  [root env]
  (let [g (some-> (get env "GOWORK") str str/trim)]
    (cond
      (= g "off") nil
      (str/blank? g) (loop [^java.io.File d (.getCanonicalFile (io/file root))]
                       (when d
                         (let [f (io/file d "go.work")]
                           (if (.isFile f) f (recur (.getParentFile d))))))
      :else (let [f (io/file g)]
              (when (.isFile f) f)))))

(defn- module-of
  "The module path in the go.mod of the directory `dir`, or nil."
  [dir]
  (ffirst (directives "module" (lines-of (io/file dir "go.mod")))))

(defn- below?
  "Is the import path `path` the module `module` or a package of it?"
  [path module]
  (or (= path module) (str/starts-with? path (str module "/"))))

(defn own-package?
  "Does the import path `path` belong to the project: to the module in `root`,
  to one that the go.work file of `env` uses, or to one that a replace in either
  file takes from a local directory? Then it is no dependency. As in go the
  longest module path decides, so a required module below the project's own path
  stays a dependency."
  [root env path]
  (let [work (go-work-file root env)
        work-lines (lines-of work)
        dirs (cons root (map #(resolved (.getParentFile ^java.io.File work) %) (use-dirs work-lines)))
        mods (map #(lines-of (io/file % "go.mod")) dirs)
        own (concat (map module-of dirs)
                    (map first (mapcat replacements (cons work-lines mods))))
        required (map first (mapcat #(directives "require" %) mods))
        longest (fn [modules]
                  (transduce (comp (remove nil?) (filter #(below? path %)) (map count)) max 0 modules))]
    (boolean (and path (pos? (longest own)) (>= (longest own) (longest required))))))

(defn vendored?
  "Does the module in `root` keep its dependencies in vendor?"
  [root]
  (.isFile (io/file root "vendor" "modules.txt")))

(defn required?
  "Does go.mod in `root` require a module that can hold the package `path`?"
  [root path]
  (boolean (some #(below? path (first %))
                 (directives "require" (lines-of (io/file root "go.mod"))))))
