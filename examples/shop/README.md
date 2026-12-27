# shop: the first example

An ordinary Clojure project. Nothing in its code or its `deps.edn` knows about
murmuration, which comes in on the command line. From this directory
(`cd examples/shop`):

    M='{:deps {murmuration/murmuration {:local/root "../.."}}}'
    clojure -Sdeps "$M" -M:test -m murmuration.run --plan     what would run, and why
    clojure -Sdeps "$M" -M:test -m murmuration.run            run it

Both compare the working tree with `HEAD`. Use `--since REVISION` for another
revision; it must be one whose tests passed.

| Edit | Tests that run |
|---|---|
| the body of `shop.price/with-tax` | `price-test`, `cart-test` |
| the schema `shop.schema/Item` | `price-test`, `cart-test` |
| the `:express` method in `shop.express` | `shipping-test` |
| `shop.greeting/hello` | `greeting-test` |
| `VERSION` or this file | none |
| the version of malli in `deps.edn` | all |

A Malli schema is a definition like any other, so what validates with it is
reached. `shop.price/line-total` also carries a Malli function schema,
`(m/=> line-total [:=> [:cat schema/Item] :int])`: it is the interface text
of the definition, beside the arities, so a schema edit moves the interface
and reaches `price-test` and `cart-test`, while a body edit under the same
schema still reaches the tests that run the body. `shipping-test` calls only
the multimethod `cost`, and any method may answer, so a change of one method
selects it.

`murmuration.example-test` makes each of these edits and checks this table.
