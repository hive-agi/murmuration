package main

import (
	"testing"
)

// TestRuleKeyLiteralsAreNotPaths: a bare "." that is an operand of + is a key
// separator, not a path, and a constant or literal whose type is a named
// string type declared in this module is not a path either. "testdata/" + name
// still counts, since that literal names a directory and is no bare dot.
func TestRuleKeyLiteralsAreNotPaths(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/target.go", "package price\n\n// Target is a named string type of this module.\ntype Target string\n\n// DefaultTarget is a key, not a path.\nconst DefaultTarget Target = \"test\"\n")
		write(t, dir, "cart/key_test.go", `package cart

import (
	"testing"

	"shop-go/price"
)

// tableName builds a table name: the dot is a key separator.
func tableName(schema string) string { return schema + "." + "targets" }

func TestKeyDot(t *testing.T) {
	if tableName("shop") != "shop.targets" {
		t.Fatal("table")
	}
	if price.DefaultTarget != "test" {
		t.Fatal("target")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if testReaches(g, "test:go:shop-go/cart.TestKeyDot", "*") {
		t.Errorf("a bare dot operand of + or a named string constant became a path string")
	}
	if !hasSubject(g, "go:shop-go/price.Target") {
		t.Errorf("the named string type is not a subject")
	}
}

// TestRulePathPrefixStillCounts: "testdata/" + name is still a path: the literal
// is a directory of the module.
func TestRulePathPrefixStillCounts(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/prefix_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestPathPrefix(t *testing.T) {
	name := "receipt.txt"
	_ = os.Setenv("RECEIPT", "testdata/"+name)
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !testReaches(g, "test:go:shop-go/report_test.TestPathPrefix", "*") {
		t.Errorf("a literal naming a directory lost the path-string rule")
	}
}
