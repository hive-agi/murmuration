package main

import (
	"testing"
)

// TestRuleMultiNameValueSpec: `var V, W = y1, y2` — the span of the whole spec
// belongs to the first name only, so W had no edges to what its own
// initializer uses. Every non-blank name of a ValueSpec with several names gets
// the edges of all uses in that spec, file and uncertain edges too (S10).
func TestRuleMultiNameValueSpec(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/limits.go", `package price

// LowLimit and HighLimit bound a price.
const LowLimit = 1
const HighLimit = 100
`)
		write(t, dir, "price/spec_test.go", `package price

import "testing"

// firstBound and secondBound are a multi-name spec with a pure initializer.
var firstBound, secondBound = LowLimit, HighLimit

func TestFirstBound(t *testing.T) {
	if firstBound == 0 {
		t.Fatal("first")
	}
}

func TestSecondBound(t *testing.T) {
	if secondBound == 0 {
		t.Fatal("second")
	}
}
`)
		write(t, dir, "price/testdata/a.txt", "alpha\n")
		write(t, dir, "price/read_test.go", `package price

import (
	"os"
	"testing"
)

// content and readErr share one ValueSpec.
var content, readErr = os.ReadFile("testdata/a.txt")

// dirEntries and readDirErr share one ValueSpec and take a computed path.
var dirEntries, readDirErr = os.ReadDir(os.Getenv("PRICE_DIR"))

func TestContent(t *testing.T) {
	if len(content) == 0 || readErr != nil {
		t.Fatal(readErr)
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, id := range []string{"go:shop-go/price.firstBound", "go:shop-go/price.secondBound"} {
		for _, target := range []string{"go:shop-go/price.LowLimit", "go:shop-go/price.HighLimit"} {
			if !hasEdge(g, id, target, "uses") {
				t.Errorf("%s has no uses edge to %s", id, target)
			}
		}
	}
	for _, id := range []string{"go:shop-go/price.content", "go:shop-go/price.readErr"} {
		if !hasEdge(g, id, "file:price/testdata/a.txt", "reads-resource") {
			t.Errorf("%s has no reads-resource edge to the literal file", id)
		}
	}
	for _, id := range []string{"go:shop-go/price.dirEntries", "go:shop-go/price.readDirErr"} {
		if !hasEdge(g, id, "*", "names-at-run-time") {
			t.Errorf("%s is not an uncertain lookup", id)
		}
	}
	got := reachAfterEditIn(t, setup, "price/limits.go", "const HighLimit = 100", "const HighLimit = 200")
	if !got["test:go:shop-go/price.TestSecondBound"] {
		t.Errorf("a change of HighLimit selects %v, want TestSecondBound", keys(got))
	}
}
