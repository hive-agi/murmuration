package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const fixture = "../../examples/shop-go"

// copyFixture copies the Go shop into a temporary directory and answers its
// path, so a test may edit it.
func copyFixture(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	src, err := filepath.Abs(fixture)
	if err != nil {
		t.Fatal(err)
	}
	err = filepath.Walk(src, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, path)
		if err != nil {
			return err
		}
		dst := filepath.Join(dir, rel)
		if info.IsDir() {
			return os.MkdirAll(dst, 0o755)
		}
		b, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		return os.WriteFile(dst, b, 0o644)
	})
	if err != nil {
		t.Fatal(err)
	}
	return dir
}

// write puts a file into the fixture copy, making its parent directory.
func write(t *testing.T, dir, rel, content string) {
	t.Helper()
	p := filepath.Join(dir, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
}

// edit replaces one occurrence of from by to in a file of the fixture copy.
func edit(t *testing.T, dir, rel, from, to string) {
	t.Helper()
	p := filepath.Join(dir, filepath.FromSlash(rel))
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	s := string(b)
	if n := countOf(s, from); n != 1 {
		t.Fatalf("edit %s: %q occurs %d times, want 1", rel, from, n)
	}
	if err := os.WriteFile(p, []byte(replaceOnce(s, from, to)), 0o644); err != nil {
		t.Fatal(err)
	}
}

func countOf(s, sub string) int {
	n := 0
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			n++
		}
	}
	return n
}

func replaceOnce(s, from, to string) string {
	for i := 0; i+len(from) <= len(s); i++ {
		if s[i:i+len(from)] == from {
			return s[:i] + to + s[i+len(from):]
		}
	}
	return s
}

func mustAnalyze(t *testing.T, dir string, tags ...string) *Graph {
	t.Helper()
	g, err := analyze(dir, tags)
	if err != nil {
		t.Fatalf("analyze: %v", err)
	}
	if len(g.Unresolved) > 0 {
		t.Logf("unresolved: %v", g.Unresolved)
	}
	return g
}

// mustAnalyzeBroken reads a module go does not build, as far as it goes.
func mustAnalyzeBroken(t *testing.T, dir string) *Graph {
	t.Helper()
	g, err := analyzeRevision(dir, nil, true)
	if err != nil {
		t.Fatalf("analyze: %v", err)
	}
	return g
}

// movedIDs is what a change of the given subjects moves, over the edges of
// one graph: the backward closure of murmuration.graph/impact, with the same
// two fail-open forms.
func movedIDs(g *Graph, changed map[string]bool) (map[string]bool, bool) {
	if len(changed) == 0 {
		return map[string]bool{}, false
	}
	if len(g.Unresolved) > 0 {
		return allTests(g), true
	}
	byTo := map[string][]string{}
	always := map[string]bool{}
	triggers := map[string]bool{}
	for _, e := range g.Edges {
		switch {
		case e.From == "*" && e.To == "*":
		case e.To == "*":
			always[e.From] = true
		case e.Kind == "affects-all" && e.From == "*":
			triggers[e.To] = true
		default:
			byTo[e.To] = append(byTo[e.To], e.From)
		}
	}
	moved := map[string]bool{}
	for id := range changed {
		moved[id] = true
	}
	for id := range always {
		moved[id] = true
	}
	for grew := true; grew; {
		grew = false
		for _, id := range keys(moved) {
			for _, from := range byTo[id] {
				if !moved[from] {
					moved[from] = true
					grew = true
				}
			}
		}
	}
	for id := range moved {
		if triggers[id] {
			return allTests(g), true
		}
	}
	return moved, false
}

func allTests(g *Graph) map[string]bool {
	all := map[string]bool{}
	for _, t := range g.Tests {
		all[t] = true
	}
	return all
}

func keys(m map[string]bool) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}

// selectedTests answers the test ids a change of the given subjects selects.
func selectedTests(g *Graph, changed ...string) map[string]bool {
	set := map[string]bool{}
	for _, id := range changed {
		set[id] = true
	}
	moved, _ := movedIDs(g, set)
	out := map[string]bool{}
	for _, id := range g.Tests {
		if moved[id] {
			out[id] = true
		}
	}
	return out
}

func subjectByID(t *testing.T, g *Graph, id string) Subject {
	t.Helper()
	for _, s := range g.Subjects {
		if s.ID == id {
			return s
		}
	}
	t.Fatalf("no subject %q", id)
	return Subject{}
}

func hasSubject(g *Graph, id string) bool {
	for _, s := range g.Subjects {
		if s.ID == id {
			return true
		}
	}
	return false
}

// changedSubjects compares two graphs by subject text.
func changedSubjects(baseline, after *Graph) []string {
	before := map[string]Subject{}
	for _, s := range baseline.Subjects {
		before[s.ID] = s
	}
	var changed []string
	for _, s := range after.Subjects {
		b, ok := before[s.ID]
		if !ok || b.Interface != s.Interface || b.Body != s.Body {
			changed = append(changed, s.ID)
		}
	}
	return changed
}

// reachAfterEdit copies the fixture, applies one edit, analyses it beside the
// baseline and answers which tests the changed subjects select, the tests an
// uncertain lookup always selects left out (see certainTests).
func reachAfterEdit(t *testing.T, rel, from, to string, tags ...string) map[string]bool {
	t.Helper()
	selection, after := reachRawAfterEdit(t, rel, from, to, tags...)
	return certainTests(after, selection)
}

// reachRawAfterEdit is the whole selection of one edit, the always-moved
// tests included, with the graph it was read from.
func reachRawAfterEdit(t *testing.T, rel, from, to string, tags ...string) (map[string]bool, *Graph) {
	t.Helper()
	return reachRawAfterEditIn(t, nil, rel, from, to, tags...)
}

// reachRawAfterEditIn is the whole selection of an edit in a fixture built by
// `setup`, the always-moved tests included.
func reachRawAfterEditIn(t *testing.T, setup func(dir string), rel, from, to string, tags ...string) (map[string]bool, *Graph) {
	t.Helper()
	return reachRawAfterEditWith(t, setup, rel, from, to, tags...)
}

// reachAfterEditIn is the certain selection of an edit in a fixture built by
// `setup`.
func reachAfterEditIn(t *testing.T, setup func(dir string), rel, from, to string, tags ...string) map[string]bool {
	t.Helper()
	selection, after := reachRawAfterEditWith(t, setup, rel, from, to, tags...)
	return certainTests(after, selection)
}

// reachRawAfterEditWith is the whole selection of an edit in a fixture built
// by `setup`, with the graph it was read from.
func reachRawAfterEditWith(t *testing.T, setup func(dir string), rel, from, to string, tags ...string) (map[string]bool, *Graph) {
	t.Helper()
	base := copyFixture(t)
	if setup != nil {
		setup(base)
	}
	baseline := mustAnalyze(t, base, tags...)
	edited := copyFixture(t)
	if setup != nil {
		setup(edited)
	}
	edit(t, edited, rel, from, to)
	after := mustAnalyze(t, edited, tags...)
	changed := changedSubjects(baseline, after)
	t.Logf("changed subjects: %v", changed)
	return selectedTests(after, changed...), after
}

// everyTestButUncertain is every test of the graph that no uncertain lookup
// already moves.
func everyTestButUncertain(g *Graph) map[string]bool {
	always := alwaysMovedTests(g)
	out := map[string]bool{}
	for _, t := range g.Tests {
		if !always[t] {
			out[t] = true
		}
	}
	return out
}

func TestRuleInterfaceImplementations(t *testing.T) {
	// an interface and its implementations reach each other, method by method
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	wantPairs := [][2]string{
		{"go:shop-go/price.Discount", "go:shop-go/price.TenPercentOff"},
		{"go:shop-go/price.Discount", "go:shop-go/price.FlatOff"},
		{"go:shop-go/price.Discount.Off", "go:shop-go/price.TenPercentOff.Off"},
		{"go:shop-go/price.Discount.Off", "go:shop-go/price.FlatOff.Off"},
	}
	for _, p := range wantPairs {
		for _, dir := range [][2]string{p, {p[1], p[0]}} {
			if !hasEdge(g, dir[0], dir[1], "implements") {
				t.Errorf("missing implements edge %s -> %s", dir[0], dir[1])
			}
		}
	}
	// a change of one implementation reaches the test that calls the interface
	got := reachAfterEdit(t, "price/price.go", "return cents - cents/10", "return cents - cents/8")
	if !sameSet(got, map[string]bool{"test:go:shop-go/price.TestDiscount": true}) {
		t.Errorf("TenPercentOff.Off selects %v", keys(got))
	}
	// and a change of the interface method moves the caller of the interface
	got = certainTests(g, selectedTests(g, "go:shop-go/price.Discount.Off"))
	if !sameSet(got, map[string]bool{"test:go:shop-go/price.TestDiscount": true}) {
		t.Errorf("Discount interface selects %v", keys(got))
	}
	// a change of one implementation reaches the other implementation too,
	// since a caller of the interface may land in either
	got = certainTests(g, selectedTests(g, "go:shop-go/price.FlatOff.Off"))
	if !got["test:go:shop-go/price.TestDiscount"] {
		t.Errorf("FlatOff.Off selects %v", keys(got))
	}
}

func hasEdge(g *Graph, from, to, kind string) bool {
	for _, e := range g.Edges {
		if e.From == from && e.To == to && e.Kind == kind {
			return true
		}
	}
	return false
}

func TestRulePackageVariablesAndInit(t *testing.T) {
	// init() belongs to the package it is declared in: a change moves the
	// package, and every test whose binary links it. A variable whose
	// initializer is pure (R18) links nothing of its own: only its users move.
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	if !hasEdge(g, "go:shop-go/cart", "go:shop-go/price", "requires") {
		t.Errorf("cart does not require price")
	}
	// the pure initializer of a package variable: the package does not move,
	// the tests that name the variable do
	if hasEdge(g, "go:shop-go/price", "go:shop-go/price.Currency", "uses") {
		t.Errorf("a pure variable links its package")
	}
	got := reachAfterEdit(t, "price/price.go", `var Currency = "BRL"`, `var Currency = "USD"`)
	if !got["test:go:shop-go/price.TestTaxBasisPoints"] {
		t.Errorf("Currency selects %v", keys(got))
	}
	// init() moves the package and every test that links it
	everyTest := everyTestButUncertain(g)
	got = reachAfterEdit(t, "price/price.go", `panic("negative tax")`, `panic("tax below zero")`)
	if !sameSet(got, everyTest) {
		t.Errorf("init() selects %v", keys(got))
	}
}

func TestRuleTestMain(t *testing.T) {
	// TestMain and what it calls move every test of its package, and only
	// that package: report_test has TestMain, which calls setup
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	if !hasSubject(g, "go:shop-go/report_test.TestMain") {
		t.Fatalf("TestMain is not a subject")
	}
	reportTests := map[string]bool{
		"test:go:shop-go/report_test.TestRender":         true,
		"test:go:shop-go/report_test.TestTemplateEmbed":  true,
		"test:go:shop-go/report_test.TestReceiptLiteral": true,
	}
	// TestReceiptComputed reads a computed path, so it is already always moved
	if always := alwaysMovedTests(g); !always["test:go:shop-go/report_test.TestReceiptComputed"] {
		t.Errorf("TestReceiptComputed should be always moved, got %v", keys(always))
	}
	// a change of what TestMain calls moves every test of the package
	got := reachAfterEdit(t, "report/report_test.go", "_ = report.Template", "_ = report.Template\n\t_ = 0")
	if !sameSet(got, reportTests) {
		t.Errorf("setup() selects %v", keys(got))
	}
	// a change of TestMain itself moves every test of the package
	got = reachAfterEdit(t, "report/report_test.go", "os.Exit(m.Run())", "os.Exit(m.Run() + 0)")
	if !sameSet(got, reportTests) {
		t.Errorf("TestMain selects %v", keys(got))
	}
}

func TestRuleLiteralFileRead(t *testing.T) {
	// a literal path in os.ReadFile and the like is an edge to that file
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt", "reads-resource") {
		t.Errorf("TestReceiptLiteral has no reads-resource edge to its testdata file")
	}
	s := subjectByID(t, g, "file:report/testdata/receipt.txt")
	if s.Kind != "file" || s.Body == "" {
		t.Errorf("file subject %+v", s)
	}
	// a change of that file selects the test that reads it and no other
	got := reachAfterEdit(t, "report/testdata/receipt.txt", "total 220", "total 222")
	if !sameSet(got, map[string]bool{"test:go:shop-go/report_test.TestReceiptLiteral": true}) {
		t.Errorf("receipt.txt selects %v", keys(got))
	}
}

func TestRuleComputedPathIsUncertain(t *testing.T) {
	// a path that is not a literal is an uncertain lookup: the test is moved
	// by every change
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptComputed", "*", "names-at-run-time") {
		t.Errorf("TestReceiptComputed has no edge to *")
	}
	if !alwaysMovedTests(g)["test:go:shop-go/report_test.TestReceiptComputed"] {
		t.Errorf("TestReceiptComputed is not always moved")
	}
	got, _ := reachRawAfterEdit(t, "price/price.go", "const TaxBasisPoints = 1100", "const TaxBasisPoints = 1200")
	if !got["test:go:shop-go/report_test.TestReceiptComputed"] {
		t.Errorf("a change elsewhere did not select TestReceiptComputed: %v", keys(got))
	}
}

func TestRuleEmbed(t *testing.T) {
	// a go:embed variable reads the files its pattern names
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	if !hasEdge(g, "go:shop-go/report.Template", "file:report/template.txt", "reads-resource") {
		t.Errorf("Template has no reads-resource edge to its embedded file")
	}
	got := reachAfterEdit(t, "report/template.txt", "total %d", "total %d\n")
	// TestMain calls setup, which reads report.Template, so every test of
	// report_test moves, and no test of another package does
	want := map[string]bool{
		"test:go:shop-go/report_test.TestTemplateEmbed":  true,
		"test:go:shop-go/report_test.TestRender":         true,
		"test:go:shop-go/report_test.TestReceiptLiteral": true,
	}
	if !sameSet(got, want) {
		t.Errorf("template.txt selects %v", keys(got))
	}
}

func TestRuleGoModAndBuildScripts(t *testing.T) {
	// go.mod, go.sum, vendor and the build scripts reach everything: each is
	// a file subject with the trigger edge "*" -> file:<path>
	base := copyFixture(t)
	write(t, base, "Makefile", "test:\n\tgo test ./...\n")
	g := mustAnalyze(t, base)
	for _, id := range []string{"file:go.mod", "file:Makefile"} {
		if !hasSubject(g, id) {
			t.Errorf("no file subject %q", id)
		}
		if !hasEdge(g, "*", id, "affects-all") {
			t.Errorf("no affects-all edge to %q", id)
		}
	}
	// an edit of go.mod selects every test, the always-moved ones included
	got, after := reachRawAfterEdit(t, "go.mod", "go 1.24", "go 1.24\n\n// edited")
	if !sameSet(got, allTests(after)) {
		t.Errorf("go.mod selects %v, want every test", keys(got))
	}
}

func TestRuleReflectIsUncertain(t *testing.T) {
	// reflect is no uncertain lookup (R19): a value the test makes names its
	// type, and the type carries the edges
	reflectTest := func(dir string) {
		write(t, dir, "price/label.go", `package price

// Label names an item: reached only through a value in a test.
func (i Item) Label() string { return "item:" + i.Name }
`)
		write(t, dir, "price/reflect_test.go", `package price

import (
	"reflect"
	"testing"
)

func TestFieldByName(t *testing.T) {
	it := Item{Name: "tea", Cents: 100, Quantity: 2}
	v := reflect.ValueOf(it)
	if v.FieldByName("Cents").Int() != 100 {
		t.Fatal("cents")
	}
}
`)
	}
	dir := copyFixture(t)
	reflectTest(dir)
	g := mustAnalyze(t, dir)
	// reflect is no uncertain lookup (R19): the type the value is made of carries
	// the edges, so a change of the tax reaches the test through Item and not
	// through "*"
	if hasEdge(g, "test:go:shop-go/price.TestFieldByName", "*", "names-at-run-time") {
		t.Errorf("TestFieldByName is still an uncertain lookup")
	}
	if !testReaches(g, "test:go:shop-go/price.TestFieldByName", "go:shop-go/price.Item") {
		t.Errorf("TestFieldByName does not reach Item")
	}
	got, _ := reachRawAfterEditIn(t, reflectTest, "price/price.go",
		"const TaxBasisPoints = 1100", "const TaxBasisPoints = 1200")
	if !got["test:go:shop-go/price.TestFieldByName"] {
		t.Errorf("a change of the tax did not select TestFieldByName: %v", keys(got))
	}
	// a change of a method of Item, reached only through the type, selects the test
	got = reachAfterEditIn(t, reflectTest, "price/label.go", "return \"item:\" + i.Name",
		"return \"line:\" + i.Name")
	if !got["test:go:shop-go/price.TestFieldByName"] {
		t.Errorf("a change of Item.Label selects %v", keys(got))
	}
}

func TestRuleTypeErrorMakesThePackageUncertain(t *testing.T) {
	// a type error in a package makes the whole package uncertain: the package
	// and every subject of it are uncertain lookups, so every test of it and
	// of what links it always runs. The graph is not marked whole-domain.
	dir := copyFixture(t)
	edit(t, dir, "cart/cart.go", "n += line", "n += line + \"oops\"")
	g := mustAnalyze(t, dir)
	if len(g.Unresolved) != 0 {
		t.Errorf("a type error marked the whole domain: %v", g.Unresolved)
	}
	if !hasEdge(g, "go:shop-go/cart", "*", "names-at-run-time") {
		t.Errorf("the package with a type error is not an uncertain lookup")
	}
	if !hasEdge(g, "go:shop-go/cart.Cart.Total", "*", "names-at-run-time") {
		t.Errorf("a subject of the package with a type error is not uncertain")
	}
	if always := alwaysMovedTests(g); !always["test:go:shop-go/cart.TestTotal"] {
		t.Errorf("TestTotal is not always moved: %v", keys(always))
	}
	// a test of another package that does not link cart is not always moved
	if always := alwaysMovedTests(g); always["test:go:shop-go/price.TestWithTax"] {
		t.Errorf("price.TestWithTax was made uncertain by a cart type error")
	}
}

func TestRuleBuildTags(t *testing.T) {
	// a graph belongs to one tag set: a file behind a tag that is not given
	// does not exist, and with the tag it does
	base := copyFixture(t)
	without := mustAnalyze(t, base)
	if hasSubject(without, "test:go:shop-go/integration.TestIntegrationTotal") {
		t.Errorf("a test behind the integration tag exists without the tag")
	}
	with := mustAnalyze(t, base, "integration")
	if !hasSubject(with, "test:go:shop-go/integration.TestIntegrationTotal") {
		t.Errorf("the integration test is missing with the tag")
	}
	// a change of the code it calls selects it only in the tag set that has it
	if hasSubject(without, "go:shop-go/integration") {
		t.Errorf("the integration package exists without the tag")
	}
	if !hasSubject(with, "go:shop-go/integration") {
		t.Errorf("the integration package is missing with the tag")
	}
	// with the tag the package links cart and price, so a change of price
	// reaches the integration test: without it, the test does not exist
	got := selectedTests(with, "go:shop-go/price.WithTax")
	if !got["test:go:shop-go/integration.TestIntegrationTotal"] {
		t.Errorf("the integration test does not reach price.WithTax: %v", keys(got))
	}
	got = selectedTests(without, "go:shop-go/price.WithTax")
	if got["test:go:shop-go/integration.TestIntegrationTotal"] {
		t.Errorf("the integration test was selected without its tag")
	}
}

func TestRuleDirectoryWalkAndSourceParsing(t *testing.T) {
	// a directory walk reads what is in the directory, and a test that parses
	// Go source reads that file
	walker := func(dir string) {
		write(t, dir, "report/walk_test.go", `package report_test

import (
	"os"
	"path/filepath"
	"testing"
)

func TestWalkTestdata(t *testing.T) {
	n := 0
	err := filepath.Walk("testdata", func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if !info.IsDir() {
			n++
		}
		return nil
	})
	if err != nil || n == 0 {
		t.Fatalf("walk: %v, %d files", err, n)
	}
}
`)
	}
	dir := copyFixture(t)
	walker(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/report_test.TestWalkTestdata", "file:report/testdata/", "reads-resource") {
		t.Errorf("TestWalkTestdata does not depend on the directory it walks")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestWalkTestdata", "*", "names-at-run-time") {
		t.Errorf("TestWalkTestdata is an uncertain lookup")
	}

	parser := func(dir string) {
		write(t, dir, "cart/parse_test.go", `package cart

import (
	"go/parser"
	"go/token"
	"testing"
)

func TestParseSource(t *testing.T) {
	if _, err := parser.ParseFile(token.NewFileSet(), "cart.go", nil, 0); err != nil {
		t.Fatal(err)
	}
}
`)
	}
	dir = copyFixture(t)
	parser(dir)
	g = mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/cart.TestParseSource", "file:cart/cart.go", "reads-resource") {
		t.Errorf("TestParseSource does not depend on the file it parses")
	}
	if hasEdge(g, "test:go:shop-go/cart.TestParseSource", "*", "names-at-run-time") {
		t.Errorf("TestParseSource is an uncertain lookup")
	}
}

func TestRuleFuzzAndExampleAreTests(t *testing.T) {
	// Fuzz and Example functions are tests too: each has a test id, and is
	// selected by what it reaches
	setup := func(dir string) {
		write(t, dir, "price/fuzz_test.go", `package price

import "testing"

func FuzzWithTax(f *testing.F) {
	f.Add(200)
	f.Fuzz(func(t *testing.T, cents int) {
		if WithTax(cents) < cents {
			t.Fatal("tax reduced the price")
		}
	})
}

func ExampleWithTax() {
	println(WithTax(200))
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, id := range []string{"test:go:shop-go/price.FuzzWithTax", "test:go:shop-go/price.ExampleWithTax"} {
		if !hasSubject(g, id) {
			t.Errorf("missing test subject %q", id)
		}
	}
	got := reachAfterEditIn(t, setup, "price/price.go", "return cents + (cents*TaxBasisPoints)/10000",
		"return cents + (cents*TaxBasisPoints)/9999")
	if !got["test:go:shop-go/price.FuzzWithTax"] || !got["test:go:shop-go/price.ExampleWithTax"] {
		t.Errorf("WithTax selects %v", keys(got))
	}
}

// testReaches answers whether a test function reaches a subject over the edges
// of a graph or, when target is "*", an uncertain lookup: the test is then
// moved by every change.
func testReaches(g *Graph, testID, target string) bool {
	byFrom := map[string][]string{}
	for _, e := range g.Edges {
		byFrom[e.From] = append(byFrom[e.From], e.To)
	}
	if target == testID {
		return true
	}
	seen := map[string]bool{testID: true}
	queue := []string{testID}
	for len(queue) > 0 {
		id := queue[0]
		queue = queue[1:]
		for _, to := range byFrom[id] {
			if to == "*" {
				if target == "*" {
					return true
				}
				continue
			}
			if to == target {
				return true
			}
			if !seen[to] {
				seen[to] = true
				queue = append(queue, to)
			}
		}
	}
	return false
}

// TestRuleInterfaceAcrossPackages: an interface of one package implemented by a
// concrete type of another, where the method signature names a type of the
// interface's package. The plain package and its test variant are different
// type objects, so the comparison is by text and not by type identity.
func TestRuleInterfaceAcrossPackages(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/pricer.go", `package price

// Pricer prices one item.
type Pricer interface {
	PriceOf(it Item) int
}
`)
		// an in-package test file in the interface's package: go/packages then
		// hands that package as a plain and a test variant, two type objects
		write(t, dir, "price/pricer_test.go", `package price

import "testing"

func TestPricerItem(t *testing.T) {
	if (Item{Cents: 1}).Cents != 1 {
		t.Fatal("item")
	}
}
`)
		write(t, dir, "cart/basket.go", `package cart

import "shop-go/price"

// Basket is a priced basket.
type Basket struct{}

// PriceOf implements price.Pricer.
func (Basket) PriceOf(it price.Item) int { return it.Cents * 3 }
`)
		write(t, dir, "cart/basket_test.go", `package cart

import (
	"testing"

	"shop-go/price"
)

func TestBasketPricer(t *testing.T) {
	var p price.Pricer = Basket{}
	if p.PriceOf(price.Item{Cents: 100, Quantity: 1}) != 300 {
		t.Fatal("price")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, pair := range [][2]string{
		{"go:shop-go/price.Pricer", "go:shop-go/cart.Basket"},
		{"go:shop-go/cart.Basket", "go:shop-go/price.Pricer"},
		{"go:shop-go/price.Pricer.PriceOf", "go:shop-go/cart.Basket.PriceOf"},
		{"go:shop-go/cart.Basket.PriceOf", "go:shop-go/price.Pricer.PriceOf"},
	} {
		if !hasEdge(g, pair[0], pair[1], "implements") {
			t.Errorf("missing implements edge %s -> %s", pair[0], pair[1])
		}
	}
	if !testReaches(g, "test:go:shop-go/cart.TestBasketPricer", "go:shop-go/cart.Basket.PriceOf") {
		t.Errorf("TestBasketPricer does not reach Basket.PriceOf")
	}
}

// TestRulePromotedMethods: a method promoted from an embedded type makes the
// outer type implement the interface, and the method edge goes to the subject
// that declares the method, which is the embedded type's method.
func TestRulePromotedMethods(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/pricer.go", `package price

// Pricer prices one item.
type Pricer interface {
	PriceOf(it Item) int
}
`)
		write(t, dir, "cart/basket.go", `package cart

import "shop-go/price"

// Basket is a priced basket.
type Basket struct{}

// PriceOf implements price.Pricer.
func (Basket) PriceOf(it price.Item) int { return it.Cents * 3 }

// Wrapped embeds Basket: PriceOf is promoted.
type Wrapped struct {
	Basket
}
`)
		write(t, dir, "cart/basket_test.go", `package cart

import (
	"testing"

	"shop-go/price"
)

func TestWrappedPricer(t *testing.T) {
	var p price.Pricer = Wrapped{}
	if p.PriceOf(price.Item{Cents: 100, Quantity: 1}) != 300 {
		t.Fatal("price")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "go:shop-go/cart.Wrapped", "go:shop-go/price.Pricer", "implements") {
		t.Errorf("Wrapped does not implement Pricer")
	}
	if !hasEdge(g, "go:shop-go/price.Pricer.PriceOf", "go:shop-go/cart.Basket.PriceOf", "implements") {
		t.Errorf("Pricer.PriceOf does not reach the promoted Basket.PriceOf")
	}
	for _, e := range g.Edges {
		if e.Kind != "implements" {
			continue
		}
		for _, id := range []string{e.From, e.To} {
			if !hasSubject(g, id) {
				t.Errorf("implements edge %s -> %s names %q, which is no subject", e.From, e.To, id)
			}
		}
	}
}

// TestRuleInterfacesOutsideTheModule: an interface that is not a package-level
// name of the module (error, fmt.Stringer, an inline or local interface, a type
// constraint, an interface of another module) is not a subject, so the named
// type that has a matching method depends on its own methods: a change of a
// method moves the caller of that interface.
func TestRuleInterfacesOutsideTheModule(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/stringer.go", `package price

// String names the line in logs: it satisfies fmt.Stringer.
func (i Item) String() string { return i.Name }

// wrap is an error wrapper: it satisfies the built-in error interface.
type wrap struct{ msg string }

func (w wrap) Error() string { return w.msg }
`)
		write(t, dir, "price/stringer_test.go", `package price

import (
	"errors"
	"fmt"
	"testing"
)

func TestStringer(t *testing.T) {
	var s fmt.Stringer = Item{Name: "tea"}
	if s.String() != "tea" {
		t.Fatal("name")
	}
	var e error = wrap{msg: "plain"}
	if !errors.Is(e, e) {
		t.Fatal("error")
	}
	var inline interface{ String() string } = Item{Name: "cup"}
	if inline.String() != "cup" {
		t.Fatal("inline")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, pair := range [][2]string{
		{"go:shop-go/price.Item", "go:shop-go/price.Item.String"},
		{"go:shop-go/price.wrap", "go:shop-go/price.wrap.Error"},
	} {
		if !hasEdge(g, pair[0], pair[1], "uses") {
			t.Errorf("missing uses edge %s -> %s for a method named by an external interface", pair[0], pair[1])
		}
	}
	if !testReaches(g, "test:go:shop-go/price.TestStringer", "go:shop-go/price.Item.String") {
		t.Errorf("TestStringer does not reach Item.String")
	}
	got := reachAfterEditIn(t, setup, "price/stringer.go", `return i.Name`, `return i.Name + "!"`)
	if !got["test:go:shop-go/price.TestStringer"] {
		t.Errorf("a change of Item.String selects %v", keys(got))
	}
}

// TestRuleOneTestBinary: the packages x and x_test run in one binary, so
// TestMain, init() and package variables of either reach every test of both.
func TestRuleOneTestBinary(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/inner_test.go", `package report

import (
	"testing"

	"shop-go/cart"
	"shop-go/price"
)

func TestInnerRender(t *testing.T) {
	c := cart.Cart{Items: []price.Item{{Name: "tea", Cents: 100, Quantity: 2}}}
	if Render(c) == "" {
		t.Fatal("empty render")
	}
}
`)
		write(t, dir, "report/share_test.go", `package report_test

import "testing"

// sharedLabel is a package variable of the external test package, set by a
// call so that declaring it runs code (R18).
var sharedLabel = label()

func label() string { return "shop" }

func TestSharedLabel(t *testing.T) {
	if sharedLabel == "" {
		t.Fatal("empty label")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	// TestMain is in report_test; the in-package test of report runs in the
	// same binary and depends on it
	if !testReaches(g, "test:go:shop-go/report.TestInnerRender", "go:shop-go/report_test.TestMain") {
		t.Errorf("TestInnerRender does not reach report_test.TestMain")
	}
	if !testReaches(g, "test:go:shop-go/report.TestInnerRender", "go:shop-go/report_test") {
		t.Errorf("TestInnerRender does not depend on the external test package")
	}
	// a change of a package variable of report_test moves the in-package test
	got := reachAfterEditIn(t, setup, "report/share_test.go", `func label() string { return "shop" }`, `func label() string { return "store" }`)
	if !got["test:go:shop-go/report.TestInnerRender"] {
		t.Errorf("a change of sharedLabel selects %v", keys(got))
	}
	got = reachAfterEditIn(t, setup, "report/report_test.go", "os.Exit(m.Run())", "os.Exit(m.Run() + 0)")
	if !got["test:go:shop-go/report.TestInnerRender"] {
		t.Errorf("a change of TestMain selects %v", keys(got))
	}
}

// TestRuleReaderUse: a reader function is followed by use, not by call. Only a
// direct call with a literal path, in a _test.go file, gives a file edge. A
// reader used as a value, as an argument or through a dot import is an
// uncertain lookup of its owner, and so is a literal read from a non-test
// file, whose relative path resolves in the directory of the test that runs.
func TestRuleReaderUse(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/load.go", `package report

import (
	"os"
	"testing"
)

// LoadTemplate reads a file at run time.
func LoadTemplate() ([]byte, error) {
	return os.ReadFile("testdata/receipt.txt")
}

var _ = testing.Short
`)
		write(t, dir, "report/use_test.go", `package report_test

import (
	"os"
	"testing"
)

var reader = os.ReadFile

func TestIndirectRead(t *testing.T) {
	if _, err := reader("testdata/receipt.txt"); err != nil {
		t.Fatal(err)
	}
}

func TestReaderValue(t *testing.T) {
	if reader == nil {
		t.Fatal("nil reader")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "go:shop-go/report.LoadTemplate", "*", "names-at-run-time") {
		t.Errorf("a literal read from a non-test file is not an uncertain lookup")
	}
	for _, e := range g.Edges {
		if e.From == "go:shop-go/report.LoadTemplate" && e.Kind == "reads-resource" {
			t.Errorf("a non-test file gave a file edge: %s -> %s", e.From, e.To)
		}
	}
	// the reader in the package variable is an uncertain lookup of the package,
	// so every test of the binary reaches "*" through it
	for _, id := range []string{
		"test:go:shop-go/report_test.TestIndirectRead",
		"test:go:shop-go/report_test.TestReaderValue",
	} {
		if !testReaches(g, id, "*") {
			t.Errorf("%s does not reach * through a reader held in a variable", id)
		}
	}
	// a direct call with a literal path in a _test.go file keeps its file edge
	if !testReaches(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt") {
		t.Errorf("a direct literal call in a test file lost its file edge")
	}
}

// TestRuleChdirInAnyPackageOfTheBinary: a package of the module that is in a
// test binary uses os.Chdir or testing's Chdir, so every literal read of the
// binary is uncertain, though the test's own package does not call Chdir (S2).
func TestRuleChdirInAnyPackageOfTheBinary(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/chdir.go", `package price

import (
	"os"
	"testing"
)

// ChdirTo changes the working directory of the process.
func ChdirTo(dir string) error { return os.Chdir(dir) }

var _ = testing.Short
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	// report_test imports cart, which imports price: price is in its binary
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "*", "names-at-run-time") {
		t.Errorf("a literal read is not uncertain in a binary whose dependency calls os.Chdir")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt", "reads-resource") {
		t.Errorf("a literal read gave a file edge in a binary whose dependency calls os.Chdir")
	}
}

// TestRuleChdirDoesNotReachAnotherBinary: a binary that does not hold the
// package calling Chdir keeps its literal file edges.
func TestRuleChdirDoesNotReachAnotherBinary(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/chdir.go", `package report

import (
	"os"
	"testing"
)

// ChdirTo changes the working directory of the process.
func ChdirTo(dir string) error { return os.Chdir(dir) }

var _ = testing.Short
`)
		write(t, dir, "price/lit_test.go", `package price

import (
	"os"
	"testing"
)

func TestPriceLiteral(t *testing.T) {
	if _, err := os.ReadFile("../report/template.txt"); err != nil {
		t.Fatal(err)
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if hasEdge(g, "test:go:shop-go/price.TestPriceLiteral", "*", "names-at-run-time") {
		t.Errorf("os.Chdir in report made price's binary uncertain")
	}
	if !hasEdge(g, "test:go:shop-go/price.TestPriceLiteral", "file:report/template.txt", "reads-resource") {
		t.Errorf("TestPriceLiteral lost its file edge")
	}
}

// TestRuleChdirMakesEveryLiteralReadUncertain: a package or its external test
// package that changes the working directory changes where every literal path
// of the binary resolves, so every literal read of both is uncertain.
func TestRuleChdirMakesEveryLiteralReadUncertain(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/chdir_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestChdir(t *testing.T) {
	if err := os.Chdir("testdata"); err != nil {
		t.Fatal(err)
	}
	defer os.Chdir("..")
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "*", "names-at-run-time") {
		t.Errorf("a literal read is not uncertain in a binary that calls os.Chdir")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt", "reads-resource") {
		t.Errorf("a literal read gave a file edge in a binary that calls os.Chdir")
	}
	// the chdir does not reach another binary
	if hasEdge(g, "test:go:shop-go/cart.TestTotal", "*", "names-at-run-time") {
		t.Errorf("os.Chdir in report_test made cart uncertain")
	}
}

// TestRuleMoreReaders: every reader whose reach the source does not bound is
// an uncertain lookup of its owner, whatever the path: os/exec, os.OpenRoot,
// os.CopyFS, os.Readlink, filepath.EvalSymlinks, io/fs.WalkDir, fs.Glob,
// fs.ReadFile, fs.ReadDir, text/template and html/template ParseFiles and
// ParseGlob (function and method), net/http Dir and ServeFile,
// crypto/tls LoadX509KeyPair, go/build, syscall.Open and syscall.Exec.
func TestRuleMoreReaders(t *testing.T) {
	cases := []struct {
		name string
		src  string
		file string
	}{
		{"text-template", `package report_test

import (
	"testing"
	"text/template"
)

func TestTemplateParse(t *testing.T) {
	if _, err := template.ParseFiles("testdata/receipt.txt"); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestTemplateParse"},
		{"html-template", `package report_test

import (
	"html/template"
	"testing"
)

func TestHTMLParse(t *testing.T) {
	if _, err := template.ParseGlob("testdata/*"); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestHTMLParse"},
		{"http-dir", `package report_test

import (
	"net/http"
	"testing"
)

func TestHTTPDir(t *testing.T) {
	_ = http.Dir("testdata")
}
`, "test:go:shop-go/report_test.TestHTTPDir"},
		{"go-build", `package report_test

import (
	"go/build"
	"testing"
)

func TestBuildImport(t *testing.T) {
	ctx := build.Default
	if _, err := ctx.ImportDir("../price", 0); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestBuildImport"},
		{"exec", `package report_test

import (
	"os/exec"
	"testing"
)

func TestExec(t *testing.T) {
	_ = exec.Command("true")
}
`, "test:go:shop-go/report_test.TestExec"},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			dir := copyFixture(t)
			write(t, dir, "report/more_"+c.name+"_test.go", c.src)
			g := mustAnalyze(t, dir)
			if !testReaches(g, c.file, "*") {
				t.Errorf("%s does not reach * over the edges", c.file)
			}
		})
	}
}

// TestRuleSourceParsers: a use of a source parser (go/parser with a computed
// path, go/build, the x/tools go/packages loader, analysistest) makes the owner
// of the use an uncertain lookup, in any package and not only in a package that
// holds tests, because it can read any file of the repository.
func TestRuleSourceParsers(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/parse.go", `package report

import (
	"go/parser"
	"go/token"
	"os"
)

// CountDecls parses a Go file.
func CountDecls() (int, error) {
	f, err := parser.ParseFile(token.NewFileSet(), os.Args[0], nil, 0)
	if err != nil {
		return 0, err
	}
	return len(f.Decls), nil
}

// RenderCart is untouched by the parser.
func RenderCart(n int) string { return "plain" }
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "go:shop-go/report.CountDecls", "*", "names-at-run-time") {
		t.Errorf("a non-test function that parses source is not an uncertain lookup")
	}
	if hasEdge(g, "go:shop-go/report.RenderCart", "*", "names-at-run-time") {
		t.Errorf("a function that does not parse source was made uncertain")
	}
	// a test of the package reaches it through the package's uses of it
	got := reachAfterEditIn(t, setup, "price/price.go",
		"const TaxBasisPoints = 1100", "const TaxBasisPoints = 1200")
	if !got["test:go:shop-go/report_test.TestRender"] {
		t.Errorf("a change elsewhere did not select report_test.TestRender, which reaches a parser: %v", keys(got))
	}
}

// TestRulePathStrings: a string literal that names an existing file or
// directory of the module (relative to the package directory or to the module
// root) and is not already a file edge makes its owner uncertain: the string
// may be handed to a library that reads it. Import paths and struct tags do
// not count.
func TestRulePathStrings(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/paths_test.go", `package report_test

import (
	"testing"
)

// receiptPath is a path string handed to a helper of a library.
var receiptPath = "testdata/receipt.txt"

func TestIndirectPath(t *testing.T) {
	if receiptPath == "" {
		t.Fatal("no path")
	}
}
`)
		write(t, dir, "cart/rootpath_test.go", `package cart

import (
	"testing"
)

// rootPath is a path relative to the module root.
var rootPath = "report/testdata/receipt.txt"

func TestRootPath(t *testing.T) {
	if rootPath == "" {
		t.Fatal("root path")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, id := range []string{
		"test:go:shop-go/report_test.TestIndirectPath",
		"test:go:shop-go/cart.TestRootPath",
	} {
		if !testReaches(g, id, "*") {
			t.Errorf("%s does not reach * although it holds a path string", id)
		}
	}
	// an import path and a struct tag are not paths
	plain := copyFixture(t)
	write(t, plain, "cart/plain_test.go", `package cart

import "testing"

func TestImportPathIsNoPath(t *testing.T) {
	if "shop-go/price" == "" {
		t.Fatal("import path")
	}
}
`)
	pg := mustAnalyze(t, plain)
	if testReaches(pg, "test:go:shop-go/cart.TestImportPathIsNoPath", "*") {
		t.Errorf("an import path string made its owner uncertain")
	}
}

// TestRuleFileSubjectIsBytesHash: a file subject whose content is not valid
// UTF-8 would lose bytes in the JSON. Its Body is a SHA-256 hex of the bytes,
// so any change of any byte moves it.
func TestRuleFileSubjectIsBytesHash(t *testing.T) {
	setup := func(dir string) {
		// 0xff is not valid UTF-8
		write(t, dir, "report/testdata/binary.bin", "\xff\xfe\x00total")
		write(t, dir, "report/binary_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestBinaryRead(t *testing.T) {
	b, err := os.ReadFile("testdata/binary.bin")
	if err != nil || len(b) == 0 {
		t.Fatal(err)
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	s := subjectByID(t, g, "file:report/testdata/binary.bin")
	if len(s.Body) != 64 {
		t.Errorf("file body is not a sha256 hex: %q", s.Body)
	}
	for _, r := range s.Body {
		if !strings.ContainsRune("0123456789abcdef", r) {
			t.Errorf("file body has a non-hex character: %q", s.Body)
			break
		}
	}
	got := reachAfterEditIn(t, setup, "report/testdata/binary.bin", "total", "total\x01")
	if !got["test:go:shop-go/report_test.TestBinaryRead"] {
		t.Errorf("a byte change in a binary file selects %v", keys(got))
	}
}

// TestRuleCommentsOutOfPackageText: a doc comment is not part of the package
// text, so editing one moves nothing; //go: and //export directives and the
// comment before import "C" stay, since the compiler reads them.
func TestRuleCommentsOutOfPackageText(t *testing.T) {
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	reportPkg := subjectByID(t, g, "go:shop-go/report")
	if strings.Contains(reportPkg.Body, "Render is one line per item") {
		t.Errorf("a doc comment is part of the package text")
	}
	if !strings.Contains(reportPkg.Body, "//go:embed template.txt") {
		t.Errorf("a //go: directive is missing from the package text")
	}
	got := reachAfterEdit(t, "price/price.go",
		"// WithTax a lines cents with the tax rate, rounded down.",
		"// WithTax adds the tax rate to a line.")
	if len(got) != 0 {
		t.Errorf("a doc comment edit selects %v", keys(got))
	}
	// a body edit still selects the tests that call the function
	got = reachAfterEdit(t, "price/price.go", "return cents + (cents*TaxBasisPoints)/10000",
		"return cents + (cents*TaxBasisPoints)/9999")
	if len(got) == 0 {
		t.Errorf("a body edit selects nothing")
	}
}

// TestRuleSignatureComparisonIgnoresNames: signatures are compared without
// parameter and result names, so Save(o Order) matches Save(order Order),
// a named result matches an unnamed one, a func-typed parameter compares by
// its types and not its inner names, and any matches interface{}.
func TestRuleSignatureComparisonIgnoresNames(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/saver.go", `package price

// Order is one order.
type Order struct{ Cents int }

// Saver saves an order.
type Saver interface {
	Save(o Order) error
}

// Named is an interface whose result is named and whose parameter is a
// function type with named parameters.
type Named interface {
	Apply(f func(x int) (y int), label string) (out error)
}
`)
		write(t, dir, "cart/saver.go", `package cart

import "shop-go/price"

// Store implements price.Saver with different parameter names.
type Store struct{}

// Save implements price.Saver.
func (Store) Save(order price.Order) error { return nil }

// NamedStore implements price.Named with other names and an unnamed result.
type NamedStore struct{}

// Apply implements price.Named.
func (NamedStore) Apply(f func(a int) int, text string) error { return nil }
`)
		write(t, dir, "cart/saver_test.go", `package cart

import (
	"testing"

	"shop-go/price"
)

func TestStoreSaver(t *testing.T) {
	var s price.Saver = Store{}
	if s.Save(price.Order{Cents: 1}) != nil {
		t.Fatal("save")
	}
	var n price.Named = NamedStore{}
	if n.Apply(func(v int) int { return v }, "x") != nil {
		t.Fatal("apply")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	for _, pair := range [][2]string{
		{"go:shop-go/price.Saver", "go:shop-go/cart.Store"},
		{"go:shop-go/price.Saver.Save", "go:shop-go/cart.Store.Save"},
		{"go:shop-go/price.Named", "go:shop-go/cart.NamedStore"},
		{"go:shop-go/price.Named.Apply", "go:shop-go/cart.NamedStore.Apply"},
	} {
		if !hasEdge(g, pair[0], pair[1], "implements") {
			t.Errorf("missing implements edge %s -> %s", pair[0], pair[1])
		}
	}
}

// TestRuleAnyIsInterfaceEmpty: any and interface{} write the same type, so a
// method taking any satisfies an interface method taking interface{} and the
// other way round.
func TestRuleAnyIsInterfaceEmpty(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/logger.go", `package price

// Logger takes a value.
type Logger interface {
	Log(v any)
}
`)
		write(t, dir, "cart/logger.go", `package cart

// Sink takes an opaque value.
type Sink struct{}

// Log implements price.Logger.
func (Sink) Log(v interface{}) {}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "go:shop-go/price.Logger", "go:shop-go/cart.Sink", "implements") {
		t.Errorf("any and interface{} did not compare equal")
	}
}

// TestRuleNonPathLiterals: an operand of a comparison or of a case clause is
// not a path string; a direct argument of a call whose result carries no text
// (here strings.HasPrefix returning bool) is not a path string either (T3).
func TestRuleNonPathLiterals(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "cart/split_test.go", `package cart

import (
	"strings"
	"testing"
)

func TestSplitDot(t *testing.T) {
	if strings.HasPrefix("a.b", ".") {
		t.Fatal("prefix")
	}
	if "a.b" == "." {
		t.Fatal("compare")
	}
	switch "a.b" {
	case ".":
		t.Fatal("case")
	}
}
`)
		// a path held in a variable keeps the rule of R8; in another package,
		// so that the package of TestSplitDot stays free of it
		write(t, dir, "report/keep_test.go", `package report_test

import "testing"

// holdPath keeps a path in a variable: it stays a path string.
var holdPath = "."

func TestHeldPath(t *testing.T) {
	if holdPath == "" {
		t.Fatal("path")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if testReaches(g, "test:go:shop-go/cart.TestSplitDot", "*") {
		t.Errorf("a bool-returning call, comparison or case operand became a path string")
	}
	if !testReaches(g, "test:go:shop-go/report_test.TestHeldPath", "*") {
		t.Errorf("a path held in a variable lost the path-string rule")
	}
}

// TestRuleNoBareKeywordsInPackageText: the package text holds no bare type, var
// or const keywords and no lone parentheses left by removed declarations, so
// adding or removing a declaration moves only the subjects it names.
func TestRuleNoBareKeywordsInPackageText(t *testing.T) {
	base := copyFixture(t)
	g := mustAnalyze(t, base)
	for _, id := range []string{"go:shop-go/price", "go:shop-go/cart"} {
		s := subjectByID(t, g, id)
		for _, line := range strings.Split(s.Body, "\n") {
			switch strings.TrimSpace(line) {
			case "type", "var", "const", "(", ")":
				t.Errorf("package text of %s holds a bare fragment %q", id, line)
			}
		}
	}
	// adding a type to a package moves that package's text, and no other
	setup := func(dir string) {
		write(t, dir, "price/extra.go", "package price\n\n// Extra is a type with no method.\ntype Extra struct{ N int }\n")
	}
	dir := copyFixture(t)
	setup(dir)
	g2 := mustAnalyze(t, dir)
	if !hasSubject(g2, "go:shop-go/price.Extra") {
		t.Fatalf("the new type is not a subject")
	}
	if subjectByID(t, g, "go:shop-go/price").Body == subjectByID(t, g2, "go:shop-go/price").Body {
		t.Errorf("adding a type did not move the package text at all")
	}
	if subjectByID(t, g, "go:shop-go/cart").Body != subjectByID(t, g2, "go:shop-go/cart").Body {
		t.Errorf("adding a type to price moved the package text of cart")
	}
}

func TestGraphHasSubjectsCallsAndTests(t *testing.T) {
	dir := copyFixture(t)
	g := mustAnalyze(t, dir)

	if g.FormatVersion != 1 || g.Lang != "go" {
		t.Fatalf("format_version=%d lang=%q", g.FormatVersion, g.Lang)
	}
	for _, id := range []string{
		"go:shop-go/price",
		"go:shop-go/price.LineTotal",
		"go:shop-go/price.WithTax",
		"go:shop-go/price.Item",
		"go:shop-go/price.TaxBasisPoints",
		"go:shop-go/price.TenPercentOff.Off",
		"go:shop-go/cart.Cart.Total",
		"go:shop-go/report.Render",
		"go:shop-go/cmd/shop",
		"test:go:shop-go/price.TestLineTotal",
		"test:go:shop-go/cart.TestTotal",
		"test:go:shop-go/report_test.TestRender",
	} {
		if !hasSubject(g, id) {
			t.Errorf("missing subject %q", id)
		}
	}

	s := subjectByID(t, g, "go:shop-go/price.WithTax")
	if s.Kind != "definition" || s.Module != "shop-go/price" || s.Name != "WithTax" {
		t.Errorf("subject %+v", s)
	}
	if got := s.Interface; got != "func(cents int) int" {
		t.Errorf("interface text %q", got)
	}
	if got := s.Body; got == "" || countOf(got, "TaxBasisPoints") == 0 {
		t.Errorf("body text %q", got)
	}

	wantEdge := true
	for _, e := range g.Edges {
		if e.From == "go:shop-go/cart.Cart.Total" && e.To == "go:shop-go/price.LineTotal" && e.Kind == "uses" {
			wantEdge = false
		}
	}
	if wantEdge {
		t.Errorf("no uses edge cart.Cart.Total -> price.LineTotal")
	}

	if len(g.Tests) != 9 {
		t.Errorf("tests: %v", g.Tests)
	}
	// WithTax is called by cart.Total, which report.Render calls: the test of
	// report_test reaches it too. price.TestLineTotal does not.
	want := map[string]bool{
		"test:go:shop-go/price.TestWithTax":      true,
		"test:go:shop-go/cart.TestTotal":         true,
		"test:go:shop-go/report_test.TestRender": true,
	}
	if got := certainTests(g, selectedTests(g, "go:shop-go/price.WithTax")); !sameSet(got, want) {
		t.Errorf("WithTax selects %v, want %v", keys(got), keys(want))
	}
}

// alwaysMovedTests are the tests a graph says are moved by every change: a
// test with a V -> "*" edge of its own, or of the package it is in.
func alwaysMovedTests(g *Graph) map[string]bool {
	always := map[string]bool{}
	for _, e := range g.Edges {
		if e.To == "*" && e.From != "*" {
			always[e.From] = true
		}
	}
	out := map[string]bool{}
	for _, t := range g.Tests {
		if always[t] {
			out[t] = true
		}
	}
	return out
}

// certainTests is what a rule selects beyond the always-moved tests: the
// tests an uncertain lookup puts in every selection are dropped, since a
// test of its own selection is what each rule is about.
func certainTests(g *Graph, selected map[string]bool) map[string]bool {
	always := alwaysMovedTests(g)
	out := map[string]bool{}
	for id := range selected {
		if !always[id] {
			out[id] = true
		}
	}
	return out
}

func sameSet(a, b map[string]bool) bool {
	if len(a) != len(b) {
		return false
	}
	for k := range a {
		if !b[k] {
			return false
		}
	}
	return true
}
