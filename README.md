![A swarm of bees leaves one glowing honeycomb cell and crosses a dark comb in which only the few cells next to it are lit](docs/img/splash.png)

# murmuration

Incremental testing. Test only what changes.

murmuration reads a Clojure project before and after a change, works out what
depends on what, and runs the test namespaces the change can reach. The project
itself needs no changes: murmuration comes in on the command line. When it
cannot tell what a change affects, it runs everything.

> An experiment, and source-available. Nothing is published from this
> repository, so you use it from a checkout.

## Example

[`examples/shop`](examples/shop) is an ordinary Clojure project with four test
namespaces. Change the tax from 10% to 20% and ask what that reaches:

```bash
cd examples/shop
sed -i 's/110/120/' src/shop/price.clj     # an edit, so there is something to select
M='{:deps {murmuration/murmuration {:local/root "../.."}}}'

clojure -Sdeps "$M" -M:test -m murmuration.run --plan   # what would run, and why
```

```
1 changed file, 2 test namespaces to run, 2 skipped
  shop.cart-test <- a-cart-adds-its-lines <- shop.cart/total <- shop.price/line-total <- shop.price/with-tax
  shop.price-test <- a-line-with-tax <- shop.price/line-total <- shop.price/with-tax
```

Read a line from right to left: `with-tax` changed, `line-total` calls it,
`total` calls that, and a test in `shop.cart-test` calls `total`. The shipping
and greeting tests cannot notice the edit, so they are skipped.

Without `--plan` it runs them, and both catch the new price:

```bash
clojure -Sdeps "$M" -M:test -m murmuration.run
```

```
Testing shop.cart-test

FAIL in (a-cart-adds-its-lines) (cart_test.clj:7)
expected: (= 330 (cart/total [{:name "tea", :cents 100, :quantity 2} {:name "cup", :cents 100, :quantity 1}]))
  actual: (not (= 330 360))

Testing shop.price-test

FAIL in (a-line-with-tax) (price_test.clj:6)
expected: (= 220 (price/line-total {:name "tea", :cents 100, :quantity 2}))
  actual: (not (= 220 240))

Ran 3 tests containing 4 assertions.
2 failures, 0 errors.
```

```bash
git checkout src/shop/price.clj            # undo the edit
```

Other edits to try:

| Edit | Tests that run |
|---|---|
| the body of `shop.price/with-tax` | `price-test`, `cart-test` |
| the body of `shop.price/line-total`, schema unchanged | `price-test`, `cart-test` |
| the function schema of `shop.price/line-total` | `price-test`, `cart-test` |
| the schema `shop.schema/Item` | `price-test`, `cart-test` |
| the `:express` method in `shop.express` | `shipping-test` |
| `shop.greeting/hello` | `greeting-test` |
| `VERSION` or the shop's README | none |
| the version of malli in `deps.edn` | all |

`murmuration.example-test` makes these edits on a copy and checks what is
selected.

## Use it on your project

Add one dependency to your `:test` alias and point `:main-opts` at
`murmuration.adapter.cognitect`. Your own `clojure -M:test` is then the test
command, with its own options, and it runs only what the change can reach.

The exact lines a project adds to `deps.edn` (with the path of your checkout):

```clojure
{:aliases {:test {:extra-paths ["test"]
                  :extra-deps {io.github.cognitect-labs/test-runner
                               {:git/tag "v0.5.1" :git/sha "dfb30dd"}
                               murmuration/murmuration {:local/root "/path/to/murmuration"}}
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
                               murmuration/murmuration {:local/root "/path/to/murmuration"}}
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
directory, with the path of your checkout:

```bash
M='{:deps {murmuration/murmuration {:local/root "/path/to/murmuration"}}}'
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
 :aside   ["VERSION" "doc/"]}    ; files no test depends on, unless its code reads files
```

## Install and versioning

Nothing is published today. murmuration is source-available and used from a
checkout, as above.

`VERSION` in the tree is the release floor (0.1.0) and only opens a new line.
The released number comes from the `v*` git tags; a release mints the next
version, deploys it and then tags it. A published version cannot be taken back.

## How it decides

1. clj-kondo reads the project at both revisions. Each becomes a graph of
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

## How far to trust it

Not enough yet to replace the full run in CI. It is measured on three libraries.
First question: when a test calls a function, is that test selected when the
function changes?

| Library | Calls from a test into a function | Test not selected | Test namespaces skipped when one function changes |
|---|---|---|---|
| hive-weave | 267 | 1 | 48.5% |
| hive-dsl | 411 | 0 | 42.4% |
| hive-test | 900 | 0 | 7.6% |

The 1 is open: a function that only a macro defines, so the analysis does not
report it. An earlier version skipped more (82.8%, 60.2% and 11.4%). It also
missed tests that read the project's own source files, so strings that name a
path now count as uncertain, and that costs these points.

The harder check: break every function, run all tests, and look at which ones
fail. This ran on hive-dsl and hive-test. Four pairs in hive-dsl had a failing
test that was not selected; each of these tests passes when it runs alone, so
they are tests that disturb each other and not missed dependencies. Ten more
breaks made by hand gave 38 failing test namespaces, and all 38 were selected.
hive-weave has not had this check.

Second question: how much would real commits have skipped? Over the last hundred
or so commits of each library:

| Library | No settings | With `:aside` | Counting source files only |
|---|---|---|---|
| hive-weave | 8.0% | 34.0% | 80.8% |
| hive-dsl | 5.6% | 18.1% | 30.1% |
| hive-test | 3.6% | 12.4% | 19.7% |

Without settings most commits select everything, because they also touch
`VERSION` or `deps.edn`. The middle column puts release and editor files aside.
Changes of `deps.edn` are the main reason left.

Only the JVM is tested. The `:cljs` branch of the hashing helper has never run.

## Inside

The core is pure `.cljc` and names no programming language. Clojure and git live
in adapters.

| Namespace | |
|---|---|
| `murmuration.subject` | what can change: a module, definition, dispatch, test, file or resource |
| `murmuration.edges` | the kinds of dependency, and the graph as plain EDN data |
| `murmuration.graph` | `impact`, `select`, and `why` for the path to a test |
| `murmuration.adapter.clojure` | a project into a graph, with clj-kondo |
| `murmuration.adapter.malli` | malli function schemas as interface text, read statically |
| `murmuration.adapter.classpath` | dependencies that call back into the project |
| `murmuration.adapter.git` | a diff into a change |
| `murmuration.adapter.baseline` | the state of the last green run |
| `murmuration.adapter.cognitect` | cognitect.test-runner with murmuration in front of it |
| `murmuration.adapter.kaocha` | kaocha plugin with murmuration in front of it |
| `murmuration.adapter.selection` | what the two runners share: state, plan, decision, record |
| `murmuration.run` | the command above |

Run its own tests with `clojure -M:test`.

The splash was drawn in GIMP through hive-gimp by
[`dev/art/splash.py`](dev/art/splash.py).

## Licence

MIT + No Capture License 1.1 ([`LICENSE`](LICENSE)), as one licence. The source
is available; it is not an OSI open source licence.
