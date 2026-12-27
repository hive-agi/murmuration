package main

// testMainEdges: TestMain runs before every test of its package and what it
// calls runs with it, so every test of the package depends on TestMain.
// TestMain's own body names its calls as any other definition does.
func (a *analyzer) testMainEdges() {
	mainByPackage := map[string]string{}
	for _, s := range a.subjects {
		if s.Name == "TestMain" && s.Kind == "definition" {
			mainByPackage[s.Module] = s.ID
		}
	}
	for _, t := range a.tests {
		if id, ok := mainByPackage[testPackage(t)]; ok && id != t {
			a.addEdge(edge(t, id, "uses"))
		}
	}
}
