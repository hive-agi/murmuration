package main

import (
	"sort"
	"strings"
)

// packageEdges: a package variable with an initializer, a constant and init()
// belong to the package they are declared in. A change to any of them moves
// the package, and from the package the change moves every test whose binary
// links it, over the :requires edges of the packages.
func (a *analyzer) packageEdges() {
	for _, pkgPath := range sortedPaths(a.pkgs) {
		modID := "go:" + pkgPath
		ids := append([]string(nil), a.pkgMembers[pkgPath]...)
		sort.Strings(ids)
		for _, id := range ids {
			a.addEdge(edge(modID, id, "uses"))
		}
	}
}

// testPackage is the package a test id names: "test:go:<pkg>.<Name>" -> <pkg>.
func testPackage(id string) string {
	s := strings.TrimPrefix(id, "test:go:")
	if i := strings.LastIndex(s, "."); i >= 0 {
		return s[:i]
	}
	return s
}
