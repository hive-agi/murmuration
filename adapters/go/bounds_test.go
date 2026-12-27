package main

import (
	"os/exec"
	"sort"
	"strings"
	"testing"
)

// TestRuleBounds: the "bounds" key maps the import path of each package that
// has tests to the sorted import paths of all packages of this module in its
// test binary, itself included. x and x_test are one binary and get the same
// list. The answer is compared with `go list -test -deps` on the fixture.
func TestRuleBounds(t *testing.T) {
	dir := copyFixture(t)
	g := mustAnalyze(t, dir)
	if g.Bounds == nil {
		t.Fatalf("the graph has no bounds key")
	}
	// what go list says: per test binary, the project packages in it
	want := goListBounds(t, dir)
	if len(want) != 4 {
		t.Fatalf("go list answered %d test packages (%v), want 4", len(want), want)
	}
	for pkg, list := range want {
		if len(list) == 0 {
			t.Fatalf("go list answered an empty bound for %s", pkg)
		}
		got := g.Bounds[pkg]
		if !sameStrings(got, list) {
			t.Errorf("bounds[%s] = %v, go list says %v", pkg, got, list)
		}
	}
	for pkg := range g.Bounds {
		if _, ok := want[pkg]; !ok {
			t.Errorf("bounds names %q, which has no tests", pkg)
		}
	}
	// x and x_test share one binary: the same list
	if !sameStrings(g.Bounds["shop-go/report"], g.Bounds["shop-go/report_test"]) {
		t.Errorf("report and report_test have different bounds: %v vs %v",
			g.Bounds["shop-go/report"], g.Bounds["shop-go/report_test"])
	}
	// a binary holds its own package and what it imports, never a stranger
	if !contains(g.Bounds["shop-go/price"], "shop-go/price") {
		t.Errorf("price's binary does not hold price: %v", g.Bounds["shop-go/price"])
	}
	if contains(g.Bounds["shop-go/price"], "shop-go/cart") {
		t.Errorf("price's binary holds cart, which it does not import: %v", g.Bounds["shop-go/price"])
	}
}

// goListBounds runs `go list -test -deps` in dir and answers, for each project
// package with tests, the project packages of its test binary.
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
		list := make([]string, 0, len(set))
		for name := range set {
			list = append(list, name)
		}
		sort.Strings(list)
		want[base] = list
		if project[base+"_test"] {
			want[base+"_test"] = list
		}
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
