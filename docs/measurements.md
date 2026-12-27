# How far to trust it

Not enough yet to replace the full run in CI. The figures below come from three
Clojure libraries and were taken before the last fixes of 0.1.0. There are no
published figures for Go yet.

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
fail. This ran on hive-dsl, hive-test and hive-weave. In hive-weave all 176
functions were broken; 120 made a test fail, giving 275 failing pairs, and every
one of those test namespaces was selected. Four pairs in hive-dsl had a failing
test that was not selected; each of these tests passes when it runs alone, so
they are tests that disturb each other and not missed dependencies. Ten more
breaks made by hand gave 38 failing test namespaces, and all 38 were selected.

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
