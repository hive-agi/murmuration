package main

import (
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"golang.org/x/tools/go/packages"
)

// TestRuleBounds: the "bounds" key maps the test binary of each package that
// has tests ("<pkg>.test") to the sorted import paths of all packages of this
// module in that binary plus the binary key itself. x and x_test are one
// binary, so there is one key <pkg>.test and no key P or P_test. The answer is
// compared with `go list -test -deps` on the fixture.
func TestRuleBounds(t *testing.T) {
	dir := copyFixture(t)
	g := mustAnalyze(t, dir)
	if g.Bounds == nil {
		t.Fatalf("the graph has no bounds key")
	}
	// what go list says: per test binary, the project packages in it
	want := goListBounds(t, dir)
	if len(want) != 3 {
		t.Fatalf("go list answered %d test binaries (%v), want 3", len(want), want)
	}
	for pkg, list := range want {
		if len(list) == 0 {
			t.Fatalf("go list answered an empty bound for %s", pkg)
		}
		got := g.Bounds[pkg]
		if !sameStrings(got, list) {
			t.Errorf("bounds[%s] = %v, go list says %v", pkg, got, list)
		}
		if !contains(got, pkg) {
			t.Errorf("bounds[%s] does not name the binary key itself: %v", pkg, got)
		}
	}
	for pkg := range g.Bounds {
		if _, ok := want[pkg]; !ok {
			t.Errorf("bounds names %q, which is no test binary of the fixture", pkg)
		}
	}
	// the old package keys are gone: report and report_test share report.test
	for _, old := range []string{"shop-go/report", "shop-go/report_test", "shop-go/cart", "shop-go/price"} {
		if _, ok := g.Bounds[old]; ok {
			t.Errorf("bounds still has a package key %q", old)
		}
	}
	// the report binary holds both report and its external test package
	for _, p := range []string{"shop-go/report", "shop-go/report_test", "shop-go/report.test"} {
		if !contains(g.Bounds["shop-go/report.test"], p) {
			t.Errorf("report.test binary does not hold %s: %v", p, g.Bounds["shop-go/report.test"])
		}
	}
	// a binary holds its own package and what it imports, never a stranger
	if !contains(g.Bounds["shop-go/price.test"], "shop-go/price") {
		t.Errorf("price's binary does not hold price: %v", g.Bounds["shop-go/price.test"])
	}
	if contains(g.Bounds["shop-go/price.test"], "shop-go/cart") {
		t.Errorf("price's binary holds cart, which it does not import: %v", g.Bounds["shop-go/price.test"])
	}
}

// TestRuleTestFileModule: a subject declared in a _test.go file is compiled
// only into the test binary of its own directory, so its module is
// "<pkg>.test" (never the module of another package's binary). Subject ids do
// not change, and subjects outside test files keep their module.
func TestRuleTestFileModule(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/fake_test.go", `package price

import "testing"

// fake is a test-only type in the package's own test binary.
type fake struct{}

func (fake) Off(cents int) int { return cents }

func helperForTest() int { return 1 }

func TestFake(t *testing.T) {
	if (fake{}).Off(100) != 100 || helperForTest() != 1 {
		t.Fatal("fake")
	}
}
`)
		write(t, dir, "report/extra_test.go", `package report_test

import "testing"

// testOnly is in the external test package.
var testOnly = "x"

func TestExtra(t *testing.T) {
	if testOnly == "" {
		t.Fatal("extra")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	cases := map[string]string{
		"test:go:shop-go/price.TestFake":           "shop-go/price.test",
		"go:shop-go/price.fake":                    "shop-go/price.test",
		"go:shop-go/price.fake.Off":                "shop-go/price.test",
		"go:shop-go/price.helperForTest":           "shop-go/price.test",
		"test:go:shop-go/report_test.TestExtra":    "shop-go/report.test",
		"go:shop-go/report_test.testOnly":          "shop-go/report.test",
		"go:shop-go/report_test":                   "shop-go/report.test",
		"go:shop-go/report_test.TestMain":           "shop-go/report.test",
		"go:shop-go/price":                         "shop-go/price",
		"go:shop-go/price.Item":                    "shop-go/price",
		"test:go:shop-go/price.TestLineTotal":       "shop-go/price.test",
		"go:shop-go/report":                        "shop-go/report",
	}
	for id, want := range cases {
		s := subjectByID(t, g, id)
		if s.Module != want {
			t.Errorf("subject %s module = %q, want %q", id, s.Module, want)
		}
	}
}

// TestRuleBoundsNoKeyWithoutTestMain: a package with tests for which no
// generated test main was loaded gets NO bounds key at all (no key means no
// bound; a bound of [itself] would cut away its dependencies and skip tests).
// Also no key when the test main or any package it imports was loaded with
// errors.
func TestRuleBoundsNoKeyWithoutTestMain(t *testing.T) {
	// a package with a test function, and no test main loaded
	dir := copyFixture(t)
	a := &analyzer{
		root:       dir,
		pkgs:       map[string]*packages.Package{"shop-go/cart": {PkgPath: "shop-go/cart", Name: "cart", Dir: filepath.Join(dir, "cart")}},
		tests:      []string{"test:go:shop-go/cart.TestTotal"},
		fileMod:    map[string]string{},
		covered:    map[string][]span{},
		owners:     map[string][]span{},
		unresolved: map[string]bool{},
	}
	a.addBounds(nil)
	if list, ok := a.bounds["shop-go/cart.test"]; ok {
		t.Errorf("a package with tests and no test main got a bound: %v", list)
	}
	if len(a.bounds) != 0 {
		t.Errorf("bounds should have no key at all, got %v", a.bounds)
	}

	// a test main loaded with errors: no key
	mkLoaded := func(mainErr, depErr bool) []*packages.Package {
		dep := &packages.Package{PkgPath: "shop-go/price", Name: "price", Dir: filepath.Join(dir, "price")}
		if depErr {
			dep.Errors = []packages.Error{{Msg: "broken"}}
		}
		main := &packages.Package{
			PkgPath: "shop-go/cart.test", Name: "main", Dir: filepath.Join(dir, "cart"),
			Imports: map[string]*packages.Package{"shop-go/price": dep},
		}
		if mainErr {
			main.Errors = []packages.Error{{Msg: "test main failed"}}
		}
		planeCart := &packages.Package{PkgPath: "shop-go/cart", Name: "cart", Dir: filepath.Join(dir, "cart")}
		planePrice := &packages.Package{PkgPath: "shop-go/price", Name: "price", Dir: filepath.Join(dir, "price")}
		return []*packages.Package{planeCart, planePrice, main}
	}
	for _, c := range []struct {
		name          string
		mainErr, depErr bool
	}{
		{"test main error", true, false},
		{"imported package error", false, true},
	} {
		a := &analyzer{
			root:       dir,
			pkgs:       map[string]*packages.Package{"shop-go/cart": {PkgPath: "shop-go/cart", Name: "cart", Dir: filepath.Join(dir, "cart")}},
			tests:      []string{"test:go:shop-go/cart.TestTotal"},
			fileMod:    map[string]string{},
			covered:    map[string][]span{},
			owners:     map[string][]span{},
			unresolved: map[string]bool{},
		}
		a.addBounds(mkLoaded(c.mainErr, c.depErr))
		if list, ok := a.bounds["shop-go/cart.test"]; ok {
			t.Errorf("%s: bounds has a key: %v", c.name, list)
		}
	}

	// the healthy case still has its key
	a = &analyzer{
		root:       dir,
		pkgs:       map[string]*packages.Package{"shop-go/cart": {PkgPath: "shop-go/cart", Name: "cart", Dir: filepath.Join(dir, "cart")}},
		tests:      []string{"test:go:shop-go/cart.TestTotal"},
		fileMod:    map[string]string{},
		covered:    map[string][]span{},
		owners:     map[string][]span{},
		unresolved: map[string]bool{},
	}
	a.addBounds(mkLoaded(false, false))
	if list, ok := a.bounds["shop-go/cart.test"]; !ok || !contains(list, "shop-go/price") {
		t.Errorf("a healthy test main gave bounds %v", a.bounds)
	}
}

// goListBounds runs `go list -test -deps` in dir and answers, for each test
// binary "<pkg>.test" of the project that has tests, the project packages of
// that binary plus the binary key itself.
func goListBounds(t *testing.T, dir string) map[string][]string {
	t.Helper()
	cmd := exec.Command("go", "list", "-test", "-deps", "-f", "{{.ImportPath}} {{.DepOnly}}", "./...")
	cmd.Dir = dir
	cmd.Env = append(cmd.Environ(), "GOFLAGS=-p=2")
	out, err := cmd.Output()
	if err != nil {
		t.Fatalf("go list: %v", err)
	}
	var all []string
	for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		f := strings.Fields(line)
		if len(f) > 0 {
			all = append(all, f[0])
		}
	}
	// go list prints "x [x.test]" for the test variant and "x.test" for the
	// binary; the package id before the space is what names the package
	project := map[string]bool{}
	for _, id := range all {
		base := id
		if i := strings.Index(base, " "); i >= 0 {
			base = base[:i]
		}
		if strings.HasPrefix(base, "shop-go/") && !strings.HasSuffix(base, ".test") {
			project[base] = true
		}
	}
	// with -test -deps the packages are the union over all binaries: the
	// per-binary split comes from the import graph, which go list also prints
	want := map[string][]string{}
	for _, id := range all {
		if !strings.HasSuffix(id, ".test") {
			continue
		}
		base := strings.TrimSuffix(id, ".test")
		// ask go list for the deps of this one binary
		cmd := exec.Command("go", "list", "-test", "-deps", "-f", "{{.ImportPath}}", base)
		cmd.Dir = dir
		cmd.Env = append(cmd.Environ(), "GOFLAGS=-p=2")
		binOut, err := cmd.Output()
		if err != nil {
			t.Fatalf("go list %s: %v", base, err)
		}
		set := map[string]bool{}
		for _, line := range strings.Split(strings.TrimSpace(string(binOut)), "\n") {
			name := line
			if i := strings.Index(name, " "); i >= 0 {
				name = name[:i]
			}
			if project[name] {
				set[name] = true
			}
		}
		// the binary key itself is part of the bound (R21)
		set[id] = true
		list := make([]string, 0, len(set))
		for name := range set {
			list = append(list, name)
		}
		sort.Strings(list)
		want[id] = list
	}
	return want
}

func sameStrings(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func contains(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}
