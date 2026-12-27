package main

import (
	"testing"
)

// TestRulePathLiteralArgumentPositionQ9b: two more forms at argument position
// never name a path. (a) strings.NewReplacer: the arguments at even index
// (0, 2, 4 ...) are old text and never a path; the ones at odd index keep the
// rule of T3. (b) WriteString of strings.Builder and of bytes.Buffer with the
// bare literal "." (exactly that text) is a piece of a longer text, like an
// operand of +, so it is no path; any other literal given to WriteString keeps
// the rule of T3.
func TestRulePathLiteralArgumentPositionQ9b(t *testing.T) {
	cases := []struct {
		name string
		body string
		want bool // whether the test must reach "*"
	}{
		{"newReplacerOldText", `r := strings.NewReplacer(".", "_", "/", "-"); if r.Replace("a.b") != "a_b" { t.Fatal("r") }`, false},
		{"newReplacerOldTextSecondPair", `r := strings.NewReplacer("-", "_", "testdata/page.tmpl", "x"); if r.Replace("a-b") != "a_b" { t.Fatal("r") }`, false},
		{"newReplacerNewTextStaysPath", `r := strings.NewReplacer("a", "testdata/page.tmpl"); if r.Replace("a") == "" { t.Fatal("r") }`, true},
		{"newReplacerNewTextDotStaysPath", `r := strings.NewReplacer("a", "."); if r.Replace("a") == "" { t.Fatal("r") }`, true},
		{"builderWriteStringDot", `var b strings.Builder; b.WriteString("."); if b.String() != "." { t.Fatal("b") }`, false},
		{"bufferWriteStringDot", `var b bytes.Buffer; b.WriteString("."); if b.String() != "." { t.Fatal("b") }`, false},
		{"builderWriteStringPath", `var b strings.Builder; b.WriteString("testdata/page.tmpl"); if b.String() == "" { t.Fatal("b") }`, true},
		{"bufferWriteStringPath", `var b bytes.Buffer; b.WriteString("testdata/page.tmpl"); if b.String() == "" { t.Fatal("b") }`, true},
		{"builderWriteStringA", `var b strings.Builder; b.WriteString("a"); if b.String() == "" { t.Fatal("b") }`, false},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			setup := func(dir string) {
				write(t, dir, "report/testdata/page.tmpl", "page template\n")
				write(t, dir, "report/argposb_test.go", `package report_test

import (
	"bytes"
	"strings"
	"testing"
)

var _ = bytes.Split
var _ = strings.Split

func TestArgPosB(t *testing.T) {
	`+c.body+`
}
`)
			}
			dir := copyFixture(t)
			setup(dir)
			g := mustAnalyze(t, dir)
			id := "test:go:shop-go/report_test.TestArgPosB"
			got := testReaches(g, id, "*")
			if got != c.want {
				t.Errorf("%s: reach * = %v, want %v", c.name, got, c.want)
			}
		})
	}
}
