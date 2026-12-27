package main

import (
	"strings"
	"testing"
)

// TestRuleRawStringWithSlashes: a raw string that holds slashes is not a
// comment, so the text after it is kept and a change there is seen. Comments
// are cut with go/scanner, not by reading lines. init() is package text, so a
// raw string with slashes inside init() lands in the package text.
func TestRuleRawStringWithSlashes(t *testing.T) {
	raw := "`http://one`"
	setup := func(dir string) {
		write(t, dir, "price/url.go", "package price\n\nvar baseURL string\n\nfunc init() {\n\tbaseURL = "+raw+"\n}\n\n// URL returns the base URL.\nfunc URL() string {\n\treturn baseURL\n}\n")
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	pkg := subjectByID(t, g, "go:shop-go/price")
	if !strings.Contains(pkg.Body, raw) {
		t.Errorf("the raw string was cut from the package text: %q", pkg.Body)
	}
	if !strings.Contains(pkg.Body, "baseURL = ") {
		t.Errorf("the init() body is missing from the package text: %q", pkg.Body)
	}
	got := reachAfterEditIn(t, setup, "price/url.go", "http://one", "https://two")
	if len(got) == 0 {
		t.Errorf("a change of the raw string selects nothing")
	}
}
