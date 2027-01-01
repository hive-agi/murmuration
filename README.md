![A swarm of bees leaves one glowing honeycomb cell and crosses a dark comb in which only the few cells next to it are lit](docs/img/splash.png)

# murmuration

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/murmuration.svg)](https://clojars.org/io.github.hive-agi/murmuration)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/murmuration)](https://cljdoc.org/d/io.github.hive-agi/murmuration/CURRENT)
[![release](https://github.com/hive-agi/murmuration/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/murmuration/actions/workflows/release.yml)
[![License: MIT + No Capture License 1.1](https://img.shields.io/badge/License-MITNC--1.1-blue.svg)](https://github.com/the-shop/mitnc/blob/v1.1/LICENSE)

<!-- /hive-badges -->

Incremental testing. Test only what changes.

murmuration reads your project before and after a change, works out what depends
on what, and runs the tests the change can reach. When it cannot tell, it runs
more tests, not fewer. Your code needs no changes.

```
1 changed file, 2 test namespaces to run, 2 skipped
  shop.cart-test <- a-cart-adds-its-lines <- shop.cart/total <- shop.price/line-total <- shop.price/with-tax
  shop.price-test <- a-line-with-tax <- shop.price/line-total <- shop.price/with-tax
```

Read a line from right to left: `with-tax` changed, `line-total` calls it,
`total` calls that, and a test calls `total`. The other two test namespaces
cannot notice the edit, so they are skipped.

> **This is a first version.** Clojure projects can run it every day; keep the
> full run in CI. The Go side also runs the selected tests, and is younger.

## Clojure

Put murmuration in front of the test runner in your `:test` alias:

```clojure
{:aliases
 {:test {:extra-paths ["test"]
         :extra-deps {io.github.cognitect-labs/test-runner
                      {:git/tag "v0.5.1" :git/sha "dfb30dd"}
                      io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}
         :main-opts ["-m" "murmuration.adapter.cognitect"]}}}
```

Then run your tests as always:

```bash
clojure -M:test
```

The first run runs everything and remembers the state. After a green run, the
next one runs only what your edits can reach. `MURMURATION=off` runs everything,
and so does CI unless you set `MURMURATION=on`.

There is a [plugin for kaocha](docs/guide.md#with-kaocha), and a
[command that changes nothing in your `deps.edn`](docs/guide.md#the-other-way-murmurationrun).

## Go

You need Go, the [Clojure CLI](https://clojure.org/guides/install_clojure) and
the analyzer, which is built from this repository:

```bash
git clone --branch v0.1.3 https://github.com/hive-agi/murmuration.git
(cd murmuration/adapters/go && go build -o ~/.local/bin/murmuration-go .)
```

In your module, with `~/.local/bin` on the `PATH`:

```bash
M='{:deps {io.github.hive-agi/murmuration {:mvn/version "0.1.3"}}}'
clojure -Sdeps "$M" -M -m murmuration.run
```

The first run runs everything and remembers the state. After a green run, the
next one gives `go test` only what your edits can reach. Add `--plan` to see
that and run nothing:

```
  shop-go/cart.TestTotal <- shop-go/cart.Cart.Total <- shop-go/price.WithTax
  shop-go/price.TestWithTax <- shop-go/price.WithTax
```

It selects single test functions. [The guide](docs/guide.md#go) has build tags,
flags for `go test`, the plan as JSON and the known limits.

## Other dialects of Clojure

`murmuration.run` also runs the tests of babashka, ClojureScript, Basilisp,
clojurust, ClojureElisp, ClojureWasm, jank (to be renamed ClojureNative),
ClojureCLR and ClojureDart, each in its own runtime.

A dialect is a small map: the features its reader takes, where its files are, how
its tests run. You can give one for a dialect that murmuration has never heard
of, and let `murmuration.conformance` try it.
[The guide](docs/guide.md#other-dialects-of-clojure) has the table, the commands
and the known limits. This needs 0.1.2 or later.

## How it works

1. An analyzer turns each revision into a graph: definitions and tests, with an
   edge from each to what it depends on. For Clojure that is clj-kondo, for Go a
   program on top of `go/packages`.
2. The two graphs and `git diff` say which definitions changed.
3. Every test that can reach a changed definition, in the old graph or the new
   one, is selected.

A test that reads files, starts programs or looks things up by a computed name
runs on every change. A changed file that nothing explains runs everything.

## How far to trust it

On three Clojure libraries, one changed function lets it skip 48.5%, 42.4% and
7.6% of the test namespaces. The last one is low because its tests read many
files. Of 1,578 calls from a test into a function it missed one, a function that
only a macro defines. The Go side is younger and has no published measurement.
[The measurements](docs/measurements.md) say how this was checked and what is
not covered.

## Roadmap

- Record what a test really reads during a green run, so that tests which read
  files can be skipped too
- Measurements on more projects, for Go first
- More languages: the core knows none, it only needs a graph as data

## Contributing

The most useful thing to send is a miss: a test that fails after a change and
that murmuration skipped. [CONTRIBUTING.md](CONTRIBUTING.md) has the rest.

To see it work, try [`examples/shop`](examples/shop).

## Licence

MIT + No Capture License 1.1 ([`LICENSE`](LICENSE)), as one licence. The source
is available; it is not an OSI open source licence.
