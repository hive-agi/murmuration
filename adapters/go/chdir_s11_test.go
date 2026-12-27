package main

import (
	"go/token"
	"testing"

	"golang.org/x/tools/go/packages"
)

// TestRuleChdirWithoutBoundsKey: chdirBinaries derives the packages of a test
// binary from a.bounds. A package with tests that has no bounds key (R23) is
// then judged by its own package only, so when ANY package of the module uses
// Chdir, a test binary without a bounds key must be marked too (S11).
func TestRuleChdirWithoutBoundsKey(t *testing.T) {
	dir := copyFixture(t)
	write(t, dir, "price/chdir.go", `package price

import "os"

// ChdirTo changes the working directory of the process.
func ChdirTo(dir string) error { return os.Chdir(dir) }
`)
	fset := token.NewFileSet()
	cfg := &packages.Config{
		Mode: packages.NeedName | packages.NeedFiles | packages.NeedCompiledGoFiles |
			packages.NeedImports | packages.NeedModule | packages.NeedTypes |
			packages.NeedTypesInfo | packages.NeedSyntax | packages.NeedForTest,
		Dir:   dir,
		Tests: true,
		Fset:  fset,
	}
	loaded, err := packages.Load(cfg, "./...")
	if err != nil {
		t.Fatalf("load: %v", err)
	}
	a := &analyzer{
		root:   dir,
		fset:   fset,
		pkgs:   map[string]*packages.Package{},
		bounds: map[string][]string{}, // no test main loaded: no bounds key (R23)
		tests: []string{
			"test:go:shop-go/cart.TestTotal",
			"test:go:shop-go/price.TestLineTotal",
		},
	}
	for _, p := range loaded {
		if p.Name == "main" {
			continue
		}
		if old, ok := a.pkgs[p.PkgPath]; ok && len(old.Syntax) >= len(p.Syntax) {
			continue
		}
		a.pkgs[p.PkgPath] = p
	}
	chdir := a.chdirBinaries(sortedPaths(a.pkgs))
	// cart's binary holds price, which calls os.Chdir; with no bounds key it
	// must be marked all the same
	if !chdir["shop-go/cart"] {
		t.Errorf("cart's test binary is not marked although price in it calls os.Chdir: %v", chdir)
	}
	if !chdir["shop-go/price"] {
		t.Errorf("price's test binary is not marked: %v", chdir)
	}
}
