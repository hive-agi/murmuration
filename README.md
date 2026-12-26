![A swarm of bees leaves one glowing honeycomb cell and crosses a dark comb in which only the few cells next to it are lit](docs/img/splash.png)

# murmuration

Run only the tests a change reaches, and say why each one runs.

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
1 changed files, 2 test namespaces to run, 2 skipped
  shop.cart-test   <- clojure:shop.cart-test/a-cart-adds-its-lines <- clojure:shop.cart/total <- clojure:shop.price/line-total <- clojure:shop.price/with-tax
  shop.price-test   <- clojure:shop.price-test/a-line-with-tax <- clojure:shop.price/line-total <- clojure:shop.price/with-tax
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
| the schema `shop.schema/Item` | `price-test`, `cart-test` |
| the `:express` method in `shop.express` | `shipping-test` |
| `shop.greeting/hello` | `greeting-test` |
| `VERSION` or the shop's README | none |
| the version of malli in `deps.edn` | all |

`murmuration.example-test` makes these edits on a copy and checks what is
selected.

## Use it on your project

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

The selection works on whole test namespaces.

## How far to trust it

Not enough yet to replace the full run in CI. It is being measured on three
libraries by breaking every function in turn and checking that the tests that
call it are selected. First pass:

| Library | Calls from a test into a function | Test not selected | Test namespaces skipped when one function changes |
|---|---|---|---|
| hive-weave | 267 | 4 | 83.3% |
| hive-dsl | 411 | 0 | 62.7% |
| hive-test | 900 | 9 | 18.6% |

The 4 were an error in the measurement. The 9 were real: namespaces named only by
a quoted symbol, and a dependency calling back into the project. Both causes are
fixed and have tests; the second pass has not finished.

Over the last hundred or so commits of each library, far less was skipped: 13.7%,
10.9% and 6.8%. Most commits also touched `VERSION` or `deps.edn`, which selected
everything. `:aside` exists for that, and its effect is not measured yet.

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
| `murmuration.adapter.classpath` | dependencies that call back into the project |
| `murmuration.adapter.git` | a diff into a change |
| `murmuration.run` | the command above |

Run its own tests with `clojure -M:test`.

The splash was drawn in GIMP through hive-gimp by
[`dev/art/splash.py`](dev/art/splash.py).

## Licence

MIT + No Capture License 1.1 ([`LICENSE`](LICENSE)), as one licence. The source
is available; it is not an OSI open source licence.
