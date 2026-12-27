package main

import "strings"

// testBinary is the package path a test binary is built for: x and x_test run
// in one binary, so both answer x.
func testBinary(pkgPath string) string {
	return strings.TrimSuffix(pkgPath, "_test")
}

// testMainEdges: TestMain runs before every test of its binary and what it
// calls runs with it, so every test of the binary depends on TestMain. Since x
// and x_test share one binary, TestMain of either reaches every test of both.
// A subject declared in a _test.go file carries its test binary "<pkg>.test"
// as its module (R21), which is the key that joins the two sides.
// TestMain's own body names its calls as any other definition does.
func (a *analyzer) testMainEdges() {
	mainByBinary := map[string]string{}
	for _, s := range a.subjects {
		if s.Name == "TestMain" && s.Kind == "definition" && strings.HasSuffix(s.Module, ".test") {
			mainByBinary[s.Module] = s.ID
		}
	}
	for _, t := range a.tests {
		binary := testBinary(testPackage(t)) + ".test"
		if id, ok := mainByBinary[binary]; ok && id != t {
			a.addEdge(edge(t, id, "uses"))
		}
	}
}

// testBinaryEdges: the packages of one test binary share init(), package
// variables and TestMain, so every test depends on every project package of
// its binary, the external test package included.
func (a *analyzer) testBinaryEdges() {
	byBinary := map[string][]string{}
	for _, path := range sortedPaths(a.pkgs) {
		byBinary[testBinary(path)] = append(byBinary[testBinary(path)], path)
	}
	for _, t := range a.tests {
		own := testPackage(t)
		for _, path := range byBinary[testBinary(own)] {
			if path == own {
				continue
			}
			a.addEdge(edge(t, "go:"+path, "uses"))
		}
	}
}
