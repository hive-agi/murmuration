package main

import (
	"sort"
	"strings"

	"golang.org/x/tools/go/packages"
)

// addBounds fills the "bounds" key of a graph: for every package path that
// has tests, the sorted import paths of all packages of this module that are
// in its test binary, itself included.
//
// The information comes from the loaded packages: go/packages loads a
// generated <pkg>.test main for each package with tests, and its Imports are
// the packages compiled into that binary. x and x_test are one binary, so both
// package paths get the same list. Only packages of this module are listed.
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
		// the package paths that carry tests: the test main's directory and
		// the external test package x_test, both keys of the same list
		var keys []string
		base := strings.TrimSuffix(p.PkgPath, ".test")
		if project[base] {
			keys = append(keys, base)
		}
		if project[base+"_test"] {
			keys = append(keys, base+"_test")
		}
		list := make([]string, 0, len(inBinary))
		for path := range inBinary {
			list = append(list, path)
		}
		sort.Strings(list)
		for _, k := range keys {
			bounds[k] = list
		}
	}
	// a package with tests but no test main seen: it is its own binary
	for _, pkgPath := range sortedPaths(a.pkgs) {
		if _, ok := bounds[pkgPath]; ok {
			continue
		}
		if !a.packageHasTests(pkgPath) {
			continue
		}
		bounds[pkgPath] = []string{pkgPath}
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
