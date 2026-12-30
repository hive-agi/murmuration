# Contributing

Issues and pull requests are welcome at
[hive-agi/murmuration](https://github.com/hive-agi/murmuration).

## The most useful report

A **miss**: a test that fails after a change and that murmuration skipped. That
is the one defect this tool must not have. Please send

- the change and the test, as small as you can make them,
- the output of `--plan`,
- the versions of murmuration, Java and, for a Go project, Go.

A test that runs without need is a cost and not a defect, but a report helps
there too, above all when one line makes most of your tests run.

## Work on the code

```bash
git clone https://github.com/hive-agi/murmuration.git
cd murmuration
clojure -M:test                       # the Clojure suite
(cd adapters/go && go vet . && go test .)   # the Go analyzer
```

- Write the failing test first. For a miss, the test shows the miss.
- When the code cannot tell, it selects more tests. Never fewer.
- The core names no programming language. What is about one language goes into
  its adapter.
- Open pull requests against `staging`. A push to `main` that changes the
  library publishes a release.

By contributing you agree that your work is published under the
[licence](LICENSE) of this repository.

## Where things are

| Place | |
|---|---|
| `murmuration.subject`, `murmuration.edges` | what can change, the kinds of dependency, and the graph as plain EDN data |
| `murmuration.graph` | `impact`, `select`, and `why` for the path to a test |
| `murmuration.run` | the command line |
| `murmuration.adapter.clojure`, `.malli`, `.classpath` | a Clojure project into a graph, with clj-kondo |
| `murmuration.language` | what an adapter for a language has to answer |
| `murmuration.dialect`, `.conformance` | what a dialect of Clojure says about itself, and the laws it is tried against |
| `murmuration.adapter.dialects`, `.dialect-runners`, `.cljs-node` | the dialects that come with the library, and how their tests run |
| `murmuration.adapter.dialect-project`, `.branches` | a project of any dialect into a graph; the branch of `#?` its reader takes |
| `murmuration.adapter.go-project` | a Go project into a graph, from the analyzer's JSON, and the `go test` calls |
| `murmuration.adapter.go-build` | the build that the go flags ask for: its tags, and whether the module compiles |
| `murmuration.adapter.last-run` | what differs from the last green run, for an adapter that remembers its runs |
| `adapters/go` | the Go analyzer, a Go program |
| `murmuration.adapter.git`, `.baseline` | a diff into a change, and the state of the last green run |
| `murmuration.adapter.cognitect`, `.kaocha`, `.selection` | the two Clojure test runners with murmuration in front |
| `measure/` | the programs behind [the measurements](docs/measurements.md) |

A new language needs a program that writes the graph as data and a small
adapter that keeps `murmuration.language/Adapter`: `:go` in
`murmuration.run/adapters` is the example.

A new dialect of Clojure needs neither. Add a map to
`murmuration.adapter.dialects`, an entry to `runtimes` in `dialect_test`, and the
installation of its runtime to `.github/workflows/dialects.yml`. All are tried
against the same laws. `MURMURATION_DIALECTS=bb,cljr clojure -M:test -n
murmuration.dialect-test` starts those runtimes here. Nothing else may ask
which dialect it has.
