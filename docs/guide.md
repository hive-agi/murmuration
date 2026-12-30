# Guide

## Clojure

Add one dependency to your `:test` alias and point `:main-opts` at
`murmuration.adapter.cognitect`. Your own `clojure -M:test` is then the test
command, with its own options, and it runs only what the change can reach.

The lines a project adds to `deps.edn`:

```clojure
{:aliases {:test {:extra-paths ["test"]
                  :extra-deps {io.github.cognitect-labs/test-runner
                               {:git/tag "v0.5.1" :git/sha "dfb30dd"}
                               io.github.hive-agi/murmuration {:mvn/version "0.1.2"}}
                  :main-opts ["-m" "murmuration.adapter.cognitect"]}}}
```

`murmuration.adapter.cognitect` takes the same options as
`cognitect.test-runner` (`-d -n -r -v -i -e -H`) and hands the rest to it.

- The first run has no baseline, so it runs everything and records the working
  tree. While the tests stay green and no option narrows the run, the next run
  compares against that record. With no edit it runs nothing and exits 0.
- A test you name with `-n`, `-r` or `-v` is the runner's own business: the
  original options go to it unchanged, no plan, nothing recorded.
- A failed run records nothing; the next run still selects what could fail.
- `MURMURATION=off` runs everything.
- In CI (`CI` set) everything runs unless `MURMURATION=on`.
- When murmuration itself cannot tell, it says so in one line and runs
  everything.
- A changed dependency in the classpath, a local checkout (`:local/root`), an
  ignored file on a classpath directory, or a different Java version makes the
  recorded baseline no longer apply, and everything runs.
- Not seen: environment variables and ignored files outside the classpath (such
  as `.env`). `MURMURATION=off` runs everything.

The baseline is kept in `.git/murmuration/baseline.edn` inside git's own
directory: outside the working tree, one entry per project directory, so no
commit holds it.

**About `:main-opts`.** When the `:test` alias already has `:main-opts` (as most
projects do, `["-m" "cognitect.test-runner"]`), adding `-m murmuration.run` on
the command line fails: `clojure -M:test -m murmuration.run` passes the command
line after the alias's own `-m`, so `cognitect.test-runner` is the main and
the trailing `murmuration.run` is its argument. Put `:main-opts` in the alias
itself and run the alias alone:

```bash
clojure -M:test                    # :main-opts ["-m" "murmuration.adapter.cognitect"]
clojure -M:test -n shop.price-test # the project's own options, passed through
```

The alias form that works for a later alias: this repository's own
`:murmur {:main-opts ["-m" "murmuration.run"]}` runs as `clojure -M:test:murmur`
(the last alias's `:main-opts` replaces the earlier one).

### With kaocha

A project that runs kaocha adds murmuration to the alias that runs it (kaocha
itself is the project's), and one line to its `tests.edn`:

```clojure
;; tests.edn - keep murmuration's plugin LAST, so it sees what the others changed
{:plugins [:kaocha.plugin/filter :murmuration.adapter.kaocha/plugin]}
```

```clojure
;; deps.edn
{:aliases {:test {:extra-deps {lambdaisland/kaocha {:mvn/version "1.91.1392"}
                               io.github.hive-agi/murmuration {:mvn/version "0.1.2"}}
                  :main-opts ["-m" "kaocha.runner"]}}}
```

Then the project's own `clojure -M:test` runs only what the change can reach.
The skipped namespaces are marked through kaocha's own `:kaocha.testable/skip`,
so `--focus`, `--skip`, suites, ns-patterns and reporters keep working.

- The same rules as above: the first run records, a failed run records nothing,
  `MURMURATION=off` runs everything, CI runs everything unless
  `MURMURATION=on`, and an error of murmuration runs everything.
- Suite ids, `--focus` and `--focus-meta` on the command line name tests: they
  always run and nothing is recorded. `--skip` and `--skip-meta` apply the plan
  and record nothing. Focus and skip in `tests.edn` are the project's normal
  run: the plan applies and the run is recorded.
- Watch mode runs everything and records nothing.
- Only `clojure.test` namespaces are skipped. Another test type (cucumber,
  cljs) is not known to murmuration and is never skipped.
- A `:kaocha.filter/focus-meta` key in `tests.edn` or in a suite that matches
  any test (one namespace you marked, say) means the rest did not run, so
  nothing is recorded and one line says so. Same when another plugin drops a
  namespace the plan wanted, or when any testable carries a load error. A
  `:kaocha.filter/skip` or `:kaocha.filter/focus` standing in `tests.edn` is
  the project's normal run and is recorded.
- A profile or `#env` value that changes `:kaocha/tests`, the `:kaocha.filter/*`
  keys, `:kaocha/bindings` or `:kaocha/plugins` makes the baseline no longer
  apply, and everything runs.
- When nothing is left kaocha warns and exits 0, and the old record stays.

### The other way: `murmuration.run`

The project needs a `deps.edn`, a git history and `clojure.test` tests. From its
directory:

```bash
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.2"}}}'
clojure -Sdeps "$M" -M:test -m murmuration.run
```

| Option | |
|---|---|
| `--plan` | say what would run and why, and run nothing |
| `--since REVISION` | compare the working tree with this revision instead of `HEAD` |

**Compare with a revision whose tests passed.** A test is skipped because it
passed there. The exit code is 1 if a selected test fails.

Settings are optional, in a `murmuration.edn` next to `deps.edn`:

```clojure
{:aliases [:test]                ; aliases of the test run; this is the default
 :aside   ["VERSION" "doc/"]     ; files no test depends on, unless its code reads files
 :kondo-exports false}           ; do not use the clj-kondo configs of dependencies
```

**clj-kondo configs of dependencies.** Many libraries ship a clj-kondo config
that says what their macros define. murmuration reads these configs from the
classpath of the test run, jars and directories, for both states it compares.
You need no `--copy-configs`, and nothing is written into your project.

- Without a config, a name that an unknown macro defines is unknown, and its
  tests run on every change. A config takes away only that. Every dependency
  that is found without the configs still counts, and what a config finds is
  added.
- Only `:lint-as` and the `:analyze-call` and `:macroexpand` hooks are used.
  Linter levels, exclusions and ignores in an export are dropped.
- Your own `.clj-kondo` wins, its `imports` included: when it says anything
  about a macro, by its name or through `:ns-groups`, the exports are not used
  for that macro.
- **Hooks are code.** clj-kondo runs them in its interpreter, as it does after
  `--copy-configs`. `:kondo-exports false` in `murmuration.edn` turns all
  exported configs off; the hooks in your own `.clj-kondo` still run.
- A config that cannot be read, or a hook that throws, is one line on the error
  output, and the names it would explain stay unknown. When a hook does not end
  within 30 seconds, or ten times what the reading without configs took if that
  is longer, one line says so and no exported config is used in that run.
- When an export outside the project changes, in a jar or in a `:local/root`
  directory, the recorded baseline no longer applies and everything runs.
  `murmuration.run --since` compares with a git revision and has no such
  record: it does not see that change.
- When your project exports a config itself, a change to any file of it, hooks
  included, runs everything.

A config is trusted in one point: that it does not say less than the macro does.
When a macro makes a name that the text does not have, such as `core-price` for
`a.core/price`, looks something up at run time, or defines something other code
can extend, and its config presents that as a plain definition or a local, the
dependency is not seen. Without the config such a test runs on every change; with
`:kondo-exports false` it does so again.

When a file on the classpath that git ignores is new, changed or gone since the
last green run, everything runs and the output names it. Two cases differ: a
source file, as long as it is there, runs the tests that reach it, and any other
file that `:aside` names does not count.

A new file that murmuration does not know runs everything, also one that an
editor or a tool writes, such as `.lsp/config.edn`. Put those in `.gitignore`.

## Go

Build the analyzer once and put it on the `PATH`:

```bash
git clone --branch v0.1.2 https://github.com/hive-agi/murmuration.git
(cd murmuration/adapters/go && go build -o ~/.local/bin/murmuration-go .)
```

Build it again when you take another version of murmuration.

The module needs a git history. From its directory:

```bash
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.2"}}}'
clojure -Sdeps "$M" -M -m murmuration.run
```

This calls `go test` for each package that has a selected test, always with
`-count=1`, so a cached result never stands for a run. The exit code is 1

- when a test fails, also when a `TestMain` hides that from `go test`,
- when a selected test did not run, for example because another test of its
  package panicked. Such a test is named,
- when a package of the module does not compile, also one without tests:
  `go list -export ./...` compiles them after the tests unless nothing changed.
  It links no program and writes no file.

It is 2 when no plan can be made, for example because of a syntax error or a
package with tests that does not load.
Running tests needs 0.1.1 or later; 0.1.0 only makes the plan.

- The first run runs everything. A green run is recorded, and the next one
  starts from it: with no edit it runs nothing. Two cases differ: a `replace`
  or a `go.work` that leads outside the module runs everything each time, and a
  `.go` file, or a file that is embedded or read by a literal path in a test
  file, runs the tests that reach it when git ignores it. When such an ignored
  file is gone, everything runs and the output names it.
- When a file changes during the run, the run is not recorded and says so. A
  file that the tests write belongs in `.gitignore`, or in `:aside`. So does
  what `-cpuprofile`, `-memprofile`, `-trace` and `-o` in `:go-flags` leave
  behind.
- A run that is not green records nothing, so the next one still selects what
  could fail.
- A test that calls `t.Skip`, itself or in a subtest, proves nothing. It is
  selected again until it runs.
- Other tags, other go flags, another `go version`, another `--key` or another
  version of murmuration runs everything, and the output names what changed.
- A run with `--since` is not recorded. `--plan` records nothing; it compares
  with the last green run, or with `HEAD` when there is none.
- The record is the file described [above](#clojure),
  `.git/murmuration/baseline.edn`. It holds one state per module, so switching
  between two sets of tags runs everything each time.

To run the tests in another way, take the plan as JSON:

```bash
clojure -Sdeps "$M" -M -m murmuration.run --plan --format json > plan.json &&
jq -r '.packages[] | "\(.package) ^(\(.tests | join("|")))$"' plan.json |
while read -r package tests; do
  go test -count=1 "$package" -run "$tests" || exit 1
done
```

When everything has to run, the plan lists every test and `all?` says why.

| Option | |
|---|---|
| `--plan` | say what would run and why, and run nothing |
| `--since REVISION` | compare with this revision instead of the last green run; its tests must have passed |
| `--tags a,b` | build tags, as for `go test -tags`. One run or plan for each set of tags you test with |
| `--key TEXT` | a fact outside the repository, such as the version of a database schema; when it changes, everything runs |
| `--format edn` or `json` | with `--plan`: the plan as one value |

Settings are optional, in a `murmuration.edn` next to `go.mod`:

```clojure
{:tags     ["integration"]
 :go-flags ["-race"]                      ; flags for go test, see below
 :analyzer ["/path/to/murmuration-go"]   ; when it is not on the PATH
 :aside    ["docs/"]}                    ; files no test depends on
```

- `:go-flags` go to `go test` as they are, after the package. Refused are
  `-tags` (use `:tags`), `-mod`, `-modfile` and `-compiler` (set them in
  `GOFLAGS`), `-overlay`, and `-coverprofile`, which each package would
  overwrite.
- `:aside` does not hide a file that a test reads by a literal path, that is
  embedded, or that the build reads.
- A test file that reads a file by a literal path depends on that file. A
  computed path, a file read by code outside the test files, a started program
  or a changed working directory makes the test run on every change of a file
  that git does not ignore.
- A change in `go.mod`, `go.sum`, `vendor`, a nested module or an assembly or C
  file runs everything.
- Not seen: environment variables, databases and other services, and a file that
  git ignores when it is read by a computed path or by code outside the test
  files. Run everything when one of them changes, for example with another
  `--key`.
- `go test` also runs a part of `go vet`. A vet error in a package without a
  selected test is not seen; run `go vet ./...` for that.
- Benchmarks are not selected. An example without an `Output` comment is
  compiled and not run, as `go test` does.
- The output of a package is printed when its tests are done, not while they
  run.

## Other dialects of Clojure

Needs 0.1.2 or later.

`murmuration.run` plans and runs the tests of these dialects. A project whose
main file is its own is recognised by that file; any other names its dialect in
a `murmuration.edn`: `{:language :cljs}`.

| Dialect | `:language` | Recognised by | Runs the tests with |
|---|---|---|---|
| [babashka](https://babashka.org) | `:bb` | `bb.edn` | `bb` |
| [ClojureScript](https://clojurescript.org) | `:cljs` | | the project's own compiler and `node` |
| [Basilisp](https://github.com/basilisp-lang/basilisp) | `:lpy` | | `basilisp test` |
| [clojurust](https://github.com/csm/clojurust) | `:cljrs` | `cljrs.edn` | `cljrs test` |
| [ClojureElisp](https://github.com/BuddhiLW/clojure-elisp) | `:cljel` | | `clel` and a batch `emacs`, for ERT tests |
| [ClojureWasm](https://github.com/BuddhiLW/ClojureWasm) | `:cljw` | | `cljw` |
| [jank](https://jank-lang.org), to be renamed ClojureNative | `:jank`; `:cljn` after the rename | | `jank`, later `cljn`; or `lein test` with a `project.clj` |
| [ClojureCLR](https://github.com/clojure/clojure-clr) | `:cljr` | `deps-clr.edn` | `cljr` |
| [ClojureDart](https://github.com/Tensegritics/ClojureDart) | `:cljd` | | `cljd.build test`, through `clojure` |

A `deps.edn` always means Clojure unless `:language` says otherwise.

The plan is made on the JVM, so you need the
[Clojure CLI](https://clojure.org/guides/install_clojure) as well as the
dialect. From the project's directory, which needs a git history:

```bash
clojure -Sdeps "$M" -M -m murmuration.run --plan   # what would run, and why
clojure -Sdeps "$M" -M -m murmuration.run          # run it
```

`$M` is the dependency on murmuration, as [above](#the-other-way-murmurationrun).
The change is what differs from `HEAD`, or from the revision of `--since`; the
last green run is not remembered. The exit code is 0 only when every selected test
ran and passed. It is 2 when no plan can be made or the runtime cannot start.

- **ClojureScript** needs `org.clojure/clojurescript` on the classpath: name the
  alias that has it (`-M:test`), or add it to `$M`. Tests use `cljs.test` and run
  on Node.js, not in a browser. For another build give your own command, below.
- **ClojureElisp** needs the directory of its Emacs Lisp runtime:
  `:load-path ["path/to/resources/clojure-elisp"]`.
- **Basilisp** runs the files that its pytest plugin reads: `test_*` and
  `*_test`.
- **ClojureCLR** and **ClojureWasm** use the `:test` alias, or the `:aliases` of
  `murmuration.edn`. A `:main-opts` in it is not used.
- **ClojureDart** needs the `:cljd` alias of its own guide, and `cljd init` done.
- **jank will be renamed ClojureNative.** Use `:jank` as long as your program is
  called `jank`, and `:cljn` once it is `cljn`; `:cljn` still reads `.jank` files
  and `:jank` branches. No program named `cljn` is released yet, so that run is
  the one entry of the table that nobody has tried.

Settings are optional, in `murmuration.edn`:

```clojure
{:language   :cljs
 :paths      ["src/main"]                 ; instead of what the project file says
 :test-paths ["src/test"]
 :run-tests  ["npm" "test"]               ; instead of the dialect's own way
 :aside      ["docs/"]}                   ; files no test depends on
```

`:run-tests` is the words of a command, run in the project's directory. Exit
code 0 has to mean that every selected test ran and passed. `:names` stands for
the selected test namespaces and `:files` for their files; a vector such as
`["-n" :name]` is repeated for each namespace. A command without any of these
runs all your tests whenever one is selected, and none when nothing is. With
`shadow-cljs`, for example, that is the one to use.

### A dialect that is not in the table

A dialect is a map that keeps the specifications in
[`murmuration.dialect`](../src/murmuration/dialect.cljc). Three keys are
required; with `:run-tests` its tests run too:

```clojure
{:id        :mine
 :syntax    {".mine" [#{:mine}]                    ; the features its reader takes
             ".cljc" [#{:mine}]}
 :layout    {:paths ["src"] :test-paths ["test"]}
 :names     {:uncertain #{mine.io mine.process}}   ; read files, start programs
 :run-tests ["mine" "test" :names]}
```

Give it as the `:language` of `murmuration.edn`, either the map itself or a
qualified symbol, `:language my.build/dialect`, for a var on the classpath. In a
var, `:layout`, `:run-tests` and `:classpath` can also be functions. Nothing in
murmuration has to change for it.

Then let murmuration try it. `violations` makes a small project in every
extension, changes it, and answers with the laws the dialect does not keep:

```clojure
(require '[murmuration.conformance :as conformance])
(conformance/violations my.build/dialect)              ; the plan
(conformance/violations my.build/dialect {:run? true}) ; and the runtime
;; => []
```

`:names` is the part it cannot check for you: a namespace of your dialect that
reads files or starts programs and is missing there can cost a miss.

### Known limits

- A project has one `:language`. In one with Clojure and ClojureScript tests,
  murmuration selects those of one and you run the others as before.
- A branch of a feature that the dialect does not name, such as `:lpy311+` in
  Basilisp, cannot be settled. A test that reaches one is always selected.
- A name of the host that is not known, such as most Emacs functions in
  ClojureElisp, does the same.
- A dependency that calls back into the project is read for babashka (`:deps` in
  `bb.edn`), Basilisp, and whatever is on the classpath of the JVM that makes the
  plan. The dependencies in a `cljrs.edn` are not read.
- A change of the runtime itself is not seen. Run everything after you update it.

## How it decides

1. The analyzer reads the project at both revisions. Each becomes a graph of
   definitions and tests, with an edge from each to what it depends on.
2. `git diff` says which files changed, and the two graphs say which definitions.
3. The selection is every test that can reach a changed definition in the old
   graph or the new one, so a deleted call still counts.

What static reading cannot settle selects more tests, not fewer:

| Case | What happens |
|---|---|
| a multimethod or protocol call | any implementation may answer, so all count |
| code that finds names at run time | its tests run on every change |
| a dependency that calls back into the project | its source is read too |
| a changed file nothing explains | all tests run |

A string that names a path of the project (such as `"src"`) is an uncertain
lookup too, so its test is always selected. A library that reads the project's
files by a default path that the project never names is not seen.

The selection works on whole test namespaces.
