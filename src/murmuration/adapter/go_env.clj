(ns murmuration.adapter.go-env
  "Starting the go command, and GOFLAGS: what go reads there, and a call that
  gets another value of it."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

(defmacro ^:private answer
  "What `body` answers, {:exit :out :err}, also when go cannot be started."
  [& body]
  `(try ~@body
        (catch java.io.IOException e#
          {:exit 1 :out "" :err (str (str/trim (str/replace (str (ex-message e#)) #"\s+" " ")) "\n")})))

(defn go!
  "Run a go command, given as for clojure.java.shell/sh: {:exit :out :err}."
  [& args]
  (answer (apply shell/sh args)))

(defn goflags
  "GOFLAGS as go reads it in `root`, from the environment or a settings file:
  {:goflags text}, or the answer of go when it cannot be read. As JSON, since
  flags in GOFLAGS itself change the printed form."
  [root]
  (let [{:keys [exit out] :as said} (go! "go" "env" "-json=true" "-u=false" "-w=false" "GOFLAGS" :dir (str root))
        text (when (= 0 exit)
               (try (get (json/parse-string out) "GOFLAGS")
                    (catch com.fasterxml.jackson.core.JsonProcessingException _ nil)))]
    (if (string? text)
      {:goflags text}
      (assoc said :exit 1))))

(defn words
  "The flags of `text`, a value of GOFLAGS, as {:name :word :written}. A word may
  stand in quotes, which hold no escapes; `:written` keeps them."
  [text]
  (for [written (re-seq #"'[^']*'|\"[^\"]*\"|[^ \t\n\r]+" text)
        :let [word (if (re-find #"^['\"]" written) (subs written 1 (dec (count written))) written)]]
    {:name (second (re-find #"^--?([^-=][^=]*)" word)) :word word :written written}))

(defn tags
  "The build tags of GOFLAGS in `root`."
  [root]
  (some->> (:goflags (goflags root)) words (filter #(= "tags" (:name %))) last :word
           (re-find #"=(.*)") second
           (#(str/split % #"[,\s]+")) (remove str/blank?)))

(defn writable?
  "Can this JVM give the value `text` to a program it starts? Under an ASCII
  locale it writes a question mark for any other character."
  [^String text]
  (or (str/starts-with? (System/getProperty "os.name") "Windows")
      (.canEncode (.newEncoder (java.nio.charset.Charset/forName
                                (or (System/getProperty "sun.jnu.encoding") "UTF-8")))
                  text)))

(defn sh-with
  "Run the command `argv` in `root` with `goflags` as GOFLAGS: {:exit :out :err}.
  Every other variable reaches it byte for byte, which it does not when the
  environment is read and passed on as strings."
  [goflags root argv]
  (let [builder (doto (ProcessBuilder. ^java.util.List (mapv str argv))
                  (.directory (io/file root)))
        env (.environment builder)]
    (when (map? shell/*sh-env*)
      (.clear env)
      (doseq [[k v] shell/*sh-env*] (.put env (name k) (str v))))
    (.put env "GOFLAGS" goflags)
    (let [process (.start builder)
          _ (.close (.getOutputStream process))
          err (future (slurp (.getErrorStream process)))
          out (slurp (.getInputStream process))]
      {:exit (.waitFor process) :out out :err @err})))

(defn go-in!
  "Run the go command `argv` in `root`, with `goflags` as GOFLAGS or, when that
  is nil, with the environment as it is."
  [goflags root argv]
  (if goflags
    (answer (sh-with goflags root argv))
    (apply go! (concat argv [:dir (str root)]))))
