# Guide

For murmuration 0.1.3. The guide of another version is under the tag of that
version.

## Clojure

Add one dependency to your `:test` alias and point `:main-opts` at
`murmuration.adapter.cognitect`. Your own `clojure -M:test` is then the test
command, with its own options, and it runs only what the change can reach.

The lines a project adds to `deps.edn`:

```clojure
{:aliases {:test {:extra-paths ["test"]
                  :extra-deps {io.github.cognitect-labs/test-runner
                               {:git/tag "v0.5.1" :git/sha "dfb30dd"}
                               io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}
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
  as `.env`). Switch murmuration off for one run after you change one.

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
                               io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}
                  :main-opts ["-m" "kaocha.runner"]}}}
```

Then the project's own `clojure -M:test` runs only what the change can reach.
The skipped namespaces are marked through kaocha's own `:kaocha.testable/skip`,
so `--focus`, `--skip`, suites, ns-patterns and reporters keep working.

- The rules above hold here too: what is recorded, `MURMURATION`, CI, and what
  happens when murmuration itself cannot tell.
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
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}}'
clojure -Sdeps "$M" -M:test -m murmuration.run
```

This needs a `:test` alias without `:main-opts`, [as said above](#clojure).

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
git clone --branch v0.1.3 https://github.com/hive-agi/murmuration.git
(cd murmuration/adapters/go && go build -o ~/.local/bin/murmuration-go .)
```

Build it again when you take another version of murmuration.

The module needs a git history. From its directory:

```bash
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}}'
clojure -Sdeps "$M" -M -m murmuration.run
```

The first run runs everything. A green run is recorded, in the file described
[above](#clojure), and the next one starts from it: with no edit it runs nothing.

murmuration calls `go test` for the packages that have a selected test, always
with `-count=1`, so a cached result never stands for a run. As with
`go test ./...`, tests of different packages run at the same time. When packages
share something, such as one database, put `-p=1` in `:go-flags`. The output of a
package is printed when the package ends.

| Option | |
|---|---|
| `--plan` | say what would run and why, and run nothing |
| `--since REVISION` | compare with this revision instead of the last green run; its tests must have passed |
| `--tags a,b` | build tags, as for `go test -tags`. One run or plan for each set of tags you test with |
| `--key TEXT` | a fact outside the repository, such as the version of a database schema; when it changes, everything runs |
| `--format edn` or `json` | with `--plan`: the plan as one value |

A run with `--since` is not recorded. `--plan` records nothing; it compares with
the last green run, or with `HEAD` when there is none.

### When a Go run is red

The exit code is 1

- when a test fails, also when a `TestMain` hides that from `go test`,
- when a selected test did not run, for example because another test of its
  package panicked. Such a test is named,
- when a package of the module does not compile, also one without tests.
  `go list -export ./...` compiles them; it links no program and writes no file,
- when a package does not pass the checks of `go vet` that `go test` runs, also
  one without a selected test. `-vet` in `:go-flags` counts, then `-vet` in
  `GOFLAGS`; `-vet=off` switches the checks off. Of `GOFLAGS` this step uses only
  `-vet` and the build flags. The oldest go tested with it is 1.19.

The last two look at the whole module, once the selected tests have passed and
unless nothing changed.

The exit code is 2 when no plan can be made, for example because of a syntax error
or a package with tests that does not load, and when the tests could not run
because something is [missing](#when-the-tests-cannot-run).

### What a Go run takes as a change

A run compares the files of the module with those of the last green run.

- A run that is not green records nothing, so the next one still selects what
  could fail.
- A change in `go.mod`, `go.sum`, `vendor`, a nested module or an assembly or C
  file runs everything.
- A `replace` or a `go.work` that leads outside the module runs everything each
  time. In 0.1.1 and 0.1.2 a `replace` in `go.mod` with an absolute path, such as
  `replace example.com/lib => /home/me/lib`, stops the plan with an error; 0.1.3
  reads it.
- Other tags, other go flags, another `go version`, another `--key` or another
  version of murmuration runs everything, and the output names what changed. The
  record holds one state per module, so switching between two sets of tags runs
  everything each time.
- A file that git ignores counts when it is a `.go` file, is embedded, or is read
  by a test file that [says which one it is](#which-files-a-go-test-reads): it runs
  the tests that reach it. When it is gone, everything runs and the output names
  it.
- When a file changes during the run, the run is not recorded and says so. A
  file that the tests write belongs in `.gitignore`, or in `:aside`. So does
  what `-cpuprofile`, `-memprofile`, `-trace` and `-o` in `:go-flags` leave
  behind.
- A test that calls `t.Skip`, itself or in a subtest, proves nothing. It is
  selected again until it runs.
- Benchmarks are not selected. An example without an `Output` comment is
  compiled and not run, as `go test` does.
- Not seen: environment variables, databases and other services, and a file that
  git ignores when it is read by a computed path or by code outside the test
  files. Run everything when one of them changes, for example with another
  `--key`.

### Settings of a Go module

They are optional, in a `murmuration.edn` next to `go.mod`:

```clojure
{:tags     ["integration"]
 :go-flags ["-race"]                      ; flags for go test, see below
 :analyzer ["/path/to/murmuration-go"]   ; when it is not on the PATH
 :aside    ["docs/"]}                    ; files no test depends on
```

- `:go-flags` go to `go test` as they are, after the package. Refused are
  `-tags` (use `:tags`), `-mod`, `-modfile` and `-compiler` (set them in
  `GOFLAGS`), `-overlay`, and `-coverprofile`: `go test` may be called more than
  once, and each call would overwrite the file. With a flag that `go test`
  accepts for one package only, such as `-cpuprofile`, the packages run one
  after the other.
- `:aside` does not hide a file that a test file is known to read, that is
  embedded, or that the build reads.

### The plan as JSON

To run the tests in another way, take the plan as data, with `$M` as above:

```bash
clojure -Sdeps "$M" -M -m murmuration.run --plan --format json > plan.json &&
jq -r '.packages[] | "\(.package) ^(\(.tests | join("|")))$"' plan.json |
while read -r package tests; do
  go test -count=1 "$package" -run "$tests" || exit 1
done
```

Put `plan.json` in `.gitignore`. When everything has to run, the plan lists every
test, `all?` says why and `because` names the files or settings that did it.

### Which files a Go test reads

A test file that reads a file depends on that file when the source says which one
it is. A computed path, a file read by code outside the test files, a started
program or a changed working directory makes the test run on every change of a file
that git does not ignore.

The analyzer follows a path through the source:

```go
const cases = "../../docs/cases"

func load(t *testing.T, name string) []byte {
	b, err := os.ReadFile(filepath.Join(cases, name))
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestOne(t *testing.T) { load(t, "one.json") } // depends on one.json only
```

- **Constants and variables.** A constant, `+`, `filepath.Join`, `Dir`, `Base`,
  `Clean` and `Abs`, and a local variable with every value it is given. A
  variable of a package is not followed.
- **Lists.** An element of a list or a map, also in a table of cases, is any of
  the elements that the source writes, as long as the list is not changed or
  handed on.
- **Helpers.** A function is followed to each of its callers, and to what it
  returns. A method, a closure's own parameter, a named result, a function that
  calls itself and one that is used as a value are not.
- **Directories.** `os.ReadDir`, `filepath.WalkDir`, `filepath.Glob` and the like
  depend on every file below the directory. One that reads the whole module runs
  on every change.
- **Temporary directories.** What lies in `t.TempDir()` or
  `os.MkdirTemp("", ...)` is no file of the module. Its name has to be sure not
  to lead out again: one the source writes, `t.Name()` in the test function
  itself, the `Name()` of an entry in a list from `os.ReadDir`, or one made with
  `strconv.Itoa` or from integers with `fmt.Sprintf`. Any other computed name, and
  a use of `os.Symlink`, makes the test run on every change.
- **Environment variables.** The value is never used, also when it is set: the
  tests may run with another one. A path that can come from `os.Getenv` makes the
  test run on every change.

#### A text that names a file

A text in the source that names a file or a directory of the module can reach
code that the analyzer does not read, and that code may open the file. So its test
runs on every change, unless all that happens to the text is one of these:

- it is the path of a function that is followed as above, such as `os.ReadFile`;
- it is compared with a constant, or its length is taken;
- it is looked up in a map;
- it is a message of the test, as in `t.Log` or `t.Fatalf`, and its type has no
  `String`, `Error`, `Format` or `GoString` method;
- it goes through variables, functions of the module that are called by name, or
  `strings`, `fmt.Sprintf` and `filepath`, and ends in one of the above.

Everything else is a use, also where it looks innocent: a named result, an error,
a panic, the name of a subtest, a logger, the output of the process, a closure, the
characters of the text one by one. So is a comparison with a text that is not
constant and goes on, also inside a function: in `strings.LastIndex(name, ".")`
the text `"."` names the directory of the package. When many tests go through such
a line, `strings.Cut` or a character, as in `strings.LastIndexByte(name, '.')`, says
the same without a text that names a file.

What is not seen: a text that is put together from pieces, none of which names a
file by itself, and then handed to a library.

### Why a test runs on every change

The plan ends with the reason and the place in the source, and the tests behind
it:

```
runs on every change:
  os.ReadFile of a computed path, report/report_test.go:43
    1 test: shop-go/report.TestReceiptComputed
```

One helper can hold many tests, so the causes with the most tests come first.
With `--format json` they are in `always`, a list of `cause` and `tests`. When a
test has several causes in different places, the plan names the nearest, and the
next one after you change that. A cause that ends with "(before the change)" is
gone from the working tree and counts for this plan only.

## Other dialects of Clojure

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
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}}'
clojure -Sdeps "$M" -M -m murmuration.run --plan   # what would run, and why
clojure -Sdeps "$M" -M -m murmuration.run          # run it
```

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

## When the tests cannot run

When something outside the project keeps the tests from running, the run is not a
failed one. It ends with an exit code of its own.

| Outcome | Exit code | |
|---|---|---|
| green | 0 | every selected test ran and passed |
| failed | 1 | a test failed, or the project does not compile or load (2 for a Go syntax error: no plan can be made) |
| not run: a program is missing | 2 | `go`, `git`, the analyzer, or the C compiler that `-race` needs, or cgo when it is switched on (see below) |
| not run: a program does not fit | 2 | an analyzer of another version, or a `go` older than `go.mod` asks for |
| not run: a dependency is missing | 2 | a Go module that cannot be fetched, or a namespace or class that is not on the classpath |

- A run that ends as not run is never recorded. It says what is missing and what
  to do, and quotes the line of the tool.
- When other tests failed, or the project does not compile either, both are said
  and the code is 1. `cognitect` differs, see below.
- A package or namespace of the project itself that is not there, after a rename
  for example, is no missing dependency: failed. In Clojure a namespace or class
  counts as the project's own when it shares its first segment with a namespace of
  the project, or the first two behind `com`, `org`, `net`, `io` and `clojure`.
- A message that murmuration does not know is not guessed: failed, with the lines
  of the tool.
- When go finds no C compiler on the `PATH` it switches cgo off by itself and
  leaves the files that need it out ("build constraints exclude all Go files"):
  failed. The compiler is named as missing for `-race`, with `CGO_ENABLED=1`, and
  when `CC` names one that is not there.
- When a Go module is missing for a tested package, neither that package nor the
  packages without tests are compiled in that run, so a type error in one of them
  shows in the next.

`murmuration.run` and `murmuration.adapter.cognitect` end with these codes. When
`cognitect` cannot make a plan, because `git` is missing for example, it runs
everything instead.

`cognitect` and kaocha load the test namespaces themselves:

- `cognitect` stops at the first one that does not load, before any test runs,
  and only that one is said. When it lacks a library the code is 2, also when
  another namespace does not compile or a test would fail.
- kaocha stops a suite at the first one that does not load, so more namespaces
  may not have run than murmuration names. The exit code stays its own, the
  number of errors and failures: 2 when two suites each lack a library.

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
lookup too: a library may read what it names, so its test runs on every change.
In Go that is so unless the analyzer knows everything that happens to the string,
[see above](#a-text-that-names-a-file). A library that reads the project's files
by a default path that the project never names is not seen.

For Go the selection works on single test functions, for Clojure and its dialects
on whole test namespaces.
