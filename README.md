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

The selection works on whole test namespaces.

## How far to trust it

Not enough yet to replace the full run in CI. It is being measured on three
libraries. First question: when a test calls a function, is that test selected
when the function changes?

| Library | Calls from a test into a function | Test not selected | Test namespaces skipped when one function changes |
|---|---|---|---|
| hive-weave | 267 | 1 | 82.8% |
| hive-dsl | 411 | 0 | 60.2% |
| hive-test | 900 | 0 | 11.4% |

The 1 is open: a function that only a macro defines, so the analysis does not
report it. An earlier pass missed 9 in hive-test; both causes are fixed. The
harder check, breaking every function and looking at which tests fail, is still
under way.

Second question: how much would real commits have skipped? Over the last hundred
or so commits of each library:

| Library | No settings | With `:aside` | Counting source files only |
|---|---|---|---|
| hive-weave | 13.4% | 54.9% | 90.8% |
| hive-dsl | 10.0% | 33.2% | 78.1% |
| hive-test | 6.3% | 23.3% | 65.6% |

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
| `murmuration.run` | the command above |

Run its own tests with `clojure -M:test`.

The splash was drawn in GIMP through hive-gimp by
[`dev/art/splash.py`](dev/art/splash.py).

## Licence

MIT + No Capture License 1.1 ([`LICENSE`](LICENSE)), as one licence. The source
is available; it is not an OSI open source licence.
