package main

import (
	"testing"
)

// TestRuleEmbedInVarBlock: a go:embed directive inside a grouped var block sits
// on the ValueSpec's Doc, not on the GenDecl's, and still gives the file edge.
func TestRuleEmbedInVarBlock(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/block.go", `package report

import _ "embed"

var (
	//go:embed template.txt
	BlockTemplate string
)
`)
		write(t, dir, "report/block_test.go", `package report_test

import (
	"testing"

	"shop-go/report"
)

func TestBlockTemplate(t *testing.T) {
	if report.BlockTemplate == "" {
		t.Fatal("block template is not embedded")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "go:shop-go/report.BlockTemplate", "file:report/template.txt", "reads-resource") {
		t.Errorf("a go:embed in a var block gave no file edge")
	}
	got := reachAfterEditIn(t, setup, "report/template.txt", "total %d", "total %d\n")
	if !got["test:go:shop-go/report_test.TestBlockTemplate"] {
		t.Errorf("a change of the embedded file selects %v", keys(got))
	}
}
