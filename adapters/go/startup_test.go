package main

import (
	"testing"
)

// TestRulePackageStartup: a package depends on a member of its own only when
// declaring it runs code: init(), and a variable whose initializer is not
// pure. A constant never links to its package, and neither does a variable
// whose initializer is a constant expression, a literal, a composite literal
// of pure elements, a name, a selector or added pure operands. Users keep
// their own edges to what they name.
func TestRulePackageStartup(t *testing.T) {
	// a table of separators is a pure initializer: a change of it moves the
	// test that names it and no other test of the package
	pure := func(dir string) {
		write(t, dir, "cart/sep_test.go", `package cart

import "testing"

// separators is a table of literals: pure.
var separators = []string{",", ";", "|"}

func TestSeparators(t *testing.T) {
	if len(separators) != 3 {
		t.Fatal("sep")
	}
}
`)
	}
	dir := copyFixture(t)
	pure(dir)
	g := mustAnalyze(t, dir)
	if hasEdge(g, "go:shop-go/cart", "go:shop-go/cart.separators", "uses") {
		t.Errorf("a pure variable links its package")
	}
	got := reachAfterEditIn(t, pure, "cart/sep_test.go", `[]string{",", ";", "|"}`, `[]string{",", ";", "|", "/"}`)
	if !got["test:go:shop-go/cart.TestSeparators"] {
		t.Errorf("a change of separators selects %v", keys(got))
	}
	if got["test:go:shop-go/cart.TestTotal"] {
		t.Errorf("a change of a pure variable selected another test of the package: %v", keys(got))
	}

	// a variable set by a function call is not pure: its package moves, and
	// every test whose binary links the package moves with it
	impure := func(dir string) {
		write(t, dir, "cart/sep_test.go", `package cart

import (
	"sort"
	"testing"
)

// keys is filled by a call: not pure.
var keys = sortedKeys(",", ";")

func sortedKeys(parts ...string) []string {
	sort.Strings(parts)
	return parts
}

func TestSeparators(t *testing.T) {
	if len(keys) != 2 {
		t.Fatal("keys")
	}
}
`)
	}
	dir2 := copyFixture(t)
	impure(dir2)
	g2 := mustAnalyze(t, dir2)
	if !hasEdge(g2, "go:shop-go/cart", "go:shop-go/cart.keys", "uses") {
		t.Errorf("a variable set by a call does not link its package")
	}
	got2 := reachAfterEditIn(t, impure, "cart/sep_test.go", `sortedKeys(",", ";")`, `sortedKeys(",", ";", "|")`)
	if !got2["test:go:shop-go/cart.TestTotal"] {
		t.Errorf("a change of a variable set by a call did not select another test of the package: %v", keys(got2))
	}

	// a constant never links to its package: a change of one moves only what
	// names it, not another test of the package
	constOnly := func(dir string) {
		write(t, dir, "cart/sep_test.go", `package cart

import "testing"

// comma is a package constant.
const comma = ","

func TestSeparators(t *testing.T) {
	if comma != "," {
		t.Fatal("comma")
	}
}
`)
	}
	dir3 := copyFixture(t)
	constOnly(dir3)
	g3 := mustAnalyze(t, dir3)
	if hasEdge(g3, "go:shop-go/cart", "go:shop-go/cart.comma", "uses") {
		t.Errorf("a constant links its package")
	}
	got3 := reachAfterEditIn(t, constOnly, "cart/sep_test.go", `const comma = ","`, `const comma = ";"`)
	if !got3["test:go:shop-go/cart.TestSeparators"] {
		t.Errorf("a constant edit did not select the test that names it: %v", keys(got3))
	}
	if got3["test:go:shop-go/cart.TestTotal"] {
		t.Errorf("a constant edit selected another test of the package: %v", keys(got3))
	}
}
