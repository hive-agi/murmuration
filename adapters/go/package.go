package main

import "sort"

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
