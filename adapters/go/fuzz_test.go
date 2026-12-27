package main

import (
	"os"
	"path/filepath"
	"testing"
)

// TestRuleFuzzTargetReadsItsCorpus: a fuzz target reads testdata/fuzz/<Name>/
// of its package without any call in the source, so it gets a reads-resource
// edge to that directory subject when the directory exists (S5).
func TestRuleFuzzTargetReadsItsCorpus(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/testdata/fuzz/FuzzWithTax/seed1", "go test fuzz v1\nint(200)\n")
		write(t, dir, "price/fuzz_test.go", `package price

import "testing"

func FuzzWithTax(f *testing.F) {
	f.Fuzz(func(t *testing.T, cents int) {
		if WithTax(cents) < cents {
			t.Fatal("tax reduced the price")
		}
	})
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	tid := "test:go:shop-go/price.FuzzWithTax"
	if !hasEdge(g, tid, "file:price/testdata/fuzz/FuzzWithTax/", "reads-resource") {
		t.Errorf("the fuzz target has no reads-resource edge to its corpus directory")
	}
	if d := subjectByID(t, g, "file:price/testdata/fuzz/FuzzWithTax/"); d.Kind != "file" || d.Module != "" {
		t.Errorf("corpus directory subject %+v", d)
	}
	got := reachAfterEditIn(t, setup, "price/testdata/fuzz/FuzzWithTax/seed1", "int(200)", "int(300)")
	if !got[tid] {
		t.Errorf("a change of a corpus seed selects %v, want %s", keys(got), tid)
	}
	// a fuzz target whose corpus directory does not exist gets no edge
	plain := copyFixture(t)
	write(t, plain, "price/fuzz_test.go", `package price

import "testing"

func FuzzNoCorpus(f *testing.F) {
	f.Fuzz(func(t *testing.T, cents int) {})
}
`)
	g2 := mustAnalyze(t, plain)
	if hasEdge(g2, "test:go:shop-go/price.FuzzNoCorpus", "file:price/testdata/fuzz/FuzzNoCorpus/", "reads-resource") {
		t.Errorf("a fuzz target with no corpus directory got an edge to it")
	}
	if _, err := os.Stat(filepath.Join(plain, "price", "testdata")); err == nil {
		t.Fatalf("the fixture unexpectedly has price/testdata")
	}
}
