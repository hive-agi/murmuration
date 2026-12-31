package main

import (
	"testing"
)

// TestRulePathLiteralHidingT3: a literal naming an existing path is hidden by
// a call only when the call's result carries no text (no string, []byte,
// []string, or a type holding them); a comparison and a case clause still hide
// it. A named string type of the module may hide a bare word only, never a
// literal with a separator that names an existing path.
func TestRulePathLiteralHidingT3(t *testing.T) {
	cases := []struct {
		name string
		body string
		want bool // whether the test must reach "*"
	}{
		{"fmtSprint", `load(t, fmt.Sprint("testdata/page.tmpl"))`, true},
		{"stringsTrim", `load(t, strings.TrimSpace("testdata/page.tmpl"))`, true},
		{"namedStringCall", `load(t, string(FixtureOf("testdata/page.tmpl")))`, true},
		{"namedStringVar", `var page Fixture = "testdata/page.tmpl"; load(t, string(page))`, true},
		{"namedStringStored", `var page Fixture = "testdata/page.tmpl"; pages := map[string]any{}; pages["x"] = page`, true},
		{"onlyCompared", `var page Fixture = "testdata/page.tmpl"; if page == "" { t.Fatal("page") }`, false},
		{"plain", `load(t, "testdata/page.tmpl")`, true},
		{"comparisonHidden", `x := "y"; if x == "testdata/page.tmpl" { t.Fatal("eq") }`, false},
		{"caseHidden", `x := "y"; switch x { case "testdata/page.tmpl": t.Fatal("case") }`, false},
		{"boolResultHidden", `if strings.EqualFold("testdata/page.tmpl", "x") { t.Fatal("eq") }`, false},
		{"namedStringBareWord", `const Default Fixture = "test"; if Default == "" { t.Fatal("default") }`, false},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			setup := func(dir string) {
				write(t, dir, "report/testdata/page.tmpl", "page template\n")
				write(t, dir, "report/helper_test.go", `package report_test

import (
	"fmt"
	"os"
	"strings"
	"testing"
)

type Fixture string

func FixtureOf(s string) Fixture { return Fixture(s) }

// load gives the text to code that the module does not hold.
func load(t *testing.T, s string) {
	t.Helper()
	_ = os.Setenv("FIXTURE", s)
}

var _ = fmt.Sprint
var _ = strings.TrimSpace
var _ = strings.EqualFold

func TestPath(t *testing.T) {
	`+c.body+`
}
`)
			}
			dir := copyFixture(t)
			setup(dir)
			g := mustAnalyze(t, dir)
			id := "test:go:shop-go/report_test.TestPath"
			got := testReaches(g, id, "*")
			if got != c.want {
				t.Errorf("%s: reach * = %v, want %v", c.name, got, c.want)
			}
		})
	}
}
