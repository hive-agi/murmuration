package main

import (
	"sort"
	"strings"

	"golang.org/x/tools/go/packages"
)

// addBounds fills the "bounds" key of a graph: for every test binary "<pkg>.test"
// that has a generated test main, the sorted import paths of all packages of
// this module in that binary, plus the binary key "<pkg>.test" itself.
//
// The information comes from the loaded packages: go/packages loads a
// generated <pkg>.test main for each package with tests, and its Imports are
// the packages compiled into that binary. x and x_test are one binary, so there
// is a single key "<pkg>.test" and no key for the package paths themselves
// (R21). Only packages of this module are listed.
func (a *analyzer) addBounds(loaded []*packages.Package) {
	// the module packages of the loader, to keep only project paths in a binary
	project := map[string]bool{}
	for _, p := range loaded {
		if !within(a.root, p.Dir) {
			continue
		}
		if strings.HasSuffix(p.PkgPath, ".test") {
			continue
		}
		project[p.PkgPath] = true
	}
	bounds := map[string][]string{}
	for _, p := range loaded {
		if p.Name != "main" || !strings.HasSuffix(p.PkgPath, ".test") {
			continue
		}
		if !within(a.root, p.Dir) {
			continue
		}
		// the packages of the module in this binary, transitively
		inBinary := map[string]bool{}
		seen := map[*packages.Package]bool{}
		var walk func(q *packages.Package)
		walk = func(q *packages.Package) {
			if q == nil || seen[q] {
				return
			}
			seen[q] = true
			// "x [x.test]" and "x_test [x.test]" carry their own path before the space
			path := q.PkgPath
			if i := strings.Index(path, " "); i >= 0 {
				path = path[:i]
			}
			if project[path] {
				inBinary[path] = true
			}
			for _, dep := range q.Imports {
				walk(dep)
			}
		}
		walk(p)
		// one key per test binary: x and x_test share "<pkg>.test"
		base := strings.TrimSuffix(p.PkgPath, ".test")
		key := p.PkgPath
		if !project[base] && !project[base+"_test"] {
			continue
		}
		inBinary[key] = true
		list := make([]string, 0, len(inBinary))
		for path := range inBinary {
			list = append(list, path)
		}
		sort.Strings(list)
		bounds[key] = list
	}
	// a package with tests but no test main seen: it is its own binary
	for _, pkgPath := range sortedPaths(a.pkgs) {
		key := testBinary(pkgPath) + ".test"
		if _, ok := bounds[key]; ok {
			continue
		}
		if !a.packageHasTests(pkgPath) {
			continue
		}
		list := []string{pkgPath, key}
		sort.Strings(list)
		bounds[key] = list
	}
	a.bounds = bounds
}

// packageHasTests: does a package path hold a test function, or is it the
// external test package of one that does?
func (a *analyzer) packageHasTests(pkgPath string) bool {
	for _, t := range a.tests {
		if testPackage(t) == pkgPath {
			return true
		}
	}
	return false
}
