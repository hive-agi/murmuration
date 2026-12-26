# murmuration

Source-available experiment in test selection from a static subject graph.
Nothing is published from this repository; it is an experiment only.

The licence is one licence, MIT + No Capture License 1.1 (`LICENSE`),
source-available and not OSI open source.

## First slice

The core is pure cljc and names no programming language.

- `murmuration.subject` — a `Subject` (`:module`, `:definition`, `:dispatch`,
  `:test`, `:file`, `:resource`) carries `:lang` and an id
  `"<lang>:<module>/<name>"` (`"file:<path>"` for a file, `"resource:<path>"`
  for a resource). It hashes the text it is given exactly; canonicalization,
  which knows a language, is the adapter's job.
- `murmuration.edges` — the neutral edge kinds `:uses`, `:requires`,
  `:implements`, `:names-at-run-time`, `:reads-resource`, `:affects-all`,
  each with `:on :interface` or `:on :body`. A graph is plain data with
  `:format-version 1`, written and read as EDN (with `clojure.edn`).
- `murmuration.graph/impact`, `murmuration.graph/select` — reverse
  reachability over the union of the old and the new edges. `:on :body`
  edges carry any move; `:on :interface` edges carry interface moves only.
  Unresolved: see the docstrings.

Adapters (Clojure only in this slice):

- `murmuration.adapter.clojure` — clj-kondo analysis into the neutral graph.
- `murmuration.adapter.git` — `git diff` into a `Change`.

Only the JVM is tested: the `:cljs` branch of the SHA-256 helper has never
been run.

## Run the tests

    clojure -M:test
