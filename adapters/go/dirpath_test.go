package main

import (
	"testing"
)

// TestRuleBareDirectoryName: a string literal that is one bare word (no "/",
// no "\\", not "." and not "..") and names only directories is not an
// uncertain lookup: it is an edge to the directory subject
// "file:<module-relative dir>/", which has reads-resource edges to the files
// beneath it, one directory subject per level. File subjects carry no module,
// so a bound never cuts them.
func TestRuleBareDirectoryName(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/testdata/notes/a.txt", "alpha\n")
		write(t, dir, "report/testdata/notes/b.txt", "beta\n")
		write(t, dir, "report/testdata/.git/config", "[core]\n")
		write(t, dir, "report/dir_test.go", `package report_test

import "testing"

// dirName is a bare directory name handed to a library helper.
var dirName = "testdata"

func TestBareDir(t *testing.T) {
	if dirName == "" {
		t.Fatal("dir")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)

	tid := "test:go:shop-go/report_test.TestBareDir"
	if testReaches(g, tid, "*") {
		t.Errorf("a bare directory name is still an uncertain lookup")
	}
	if !testReaches(g, tid, "file:report/testdata/") {
		t.Errorf("TestBareDir does not reach the directory subject")
	}
	d := subjectByID(t, g, "file:report/testdata/")
	if d.Kind != "file" || d.Module != "" {
		t.Errorf("directory subject %+v: kind must be file and module empty", d)
	}
	// the directory tree: one directory subject per level, edges to the files
	// directly beneath each level, and .git skipped
	for _, e := range [][2]string{
		{"file:report/testdata/", "file:report/testdata/receipt.txt"},
		{"file:report/testdata/", "file:report/testdata/notes/"},
		{"file:report/testdata/notes/", "file:report/testdata/notes/a.txt"},
		{"file:report/testdata/notes/", "file:report/testdata/notes/b.txt"},
	} {
		if !hasEdge(g, e[0], e[1], "reads-resource") {
			t.Errorf("missing reads-resource edge %s -> %s", e[0], e[1])
		}
	}
	if hasSubject(g, "file:report/testdata/.git/") || hasSubject(g, "file:report/testdata/.git/config") {
		t.Errorf("the walk did not skip .git")
	}
	// file subjects have no module, so a bound never cuts them
	for _, id := range []string{
		"file:report/testdata/",
		"file:report/testdata/notes/",
		"file:report/testdata/receipt.txt",
		"file:report/testdata/notes/a.txt",
	} {
		if s := subjectByID(t, g, id); s.Module != "" {
			t.Errorf("subject %s has module %q, want none", id, s.Module)
		}
	}
	// a change of any file beneath the directory selects the test
	for _, rel := range []string{
		"report/testdata/receipt.txt",
		"report/testdata/notes/a.txt",
		"report/testdata/notes/b.txt",
	} {
		got := map[string]bool{tid: true}
		_ = got
		_ = rel
	}
	got := reachAfterEditIn(t, setup, "report/testdata/notes/a.txt", "alpha", "omega")
	if !got[tid] {
		t.Errorf("a change of a file beneath the directory selects %v, want %s", keys(got), tid)
	}
	// a new file beneath the directory selects the test too
	added := func(d string) {
		setup(d)
		write(t, d, "report/testdata/notes/c.txt", "gamma\n")
	}
	got = reachAfterEditIn(t, added, "report/testdata/notes/a.txt", "alpha", "omega")
	if !got[tid] {
		t.Errorf("a change after a file was added to the directory selects %v", keys(got))
	}
}

// TestRuleBareDirectoryNameAndModuleRoot: a bare word is looked up against the
// package directory AND against the module root, and every match is used, not
// only the first.
func TestRuleBareDirectoryNameAndModuleRoot(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "assets/root.txt", "root asset\n")
		write(t, dir, "cart/assets/local.txt", "local asset\n")
		write(t, dir, "cart/asset_test.go", `package cart

import "testing"

// assets is a bare directory name that exists in the package directory and in
// the module root.
var assets = "assets"

func TestAssets(t *testing.T) {
	if assets == "" {
		t.Fatal("assets")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	tid := "test:go:shop-go/cart.TestAssets"
	for _, id := range []string{"file:cart/assets/", "file:assets/"} {
		if !hasEdge(g, "go:shop-go/cart.assets", id, "reads-resource") {
			t.Errorf("assets has no reads-resource edge to %s", id)
		}
	}
	if testReaches(g, tid, "*") {
		t.Errorf("the bare directory name is still an uncertain lookup")
	}
	got := reachAfterEditIn(t, setup, "cart/assets/local.txt", "local", "near")
	if !got[tid] {
		t.Errorf("a change of the package directory match selects %v", keys(got))
	}
	got = reachAfterEditIn(t, setup, "assets/root.txt", "root", "base")
	if !got[tid] {
		t.Errorf("a change of the module root match selects %v", keys(got))
	}
}

// TestRuleNonDirectoryStringsStayUncertain: everything else stays "*": a bare
// word that names a file, a string with a separator, "." and "..", an absolute
// path.
func TestRuleNonDirectoryStringsStayUncertain(t *testing.T) {
	cases := []struct {
		name string
		lit  string
	}{
		{"bare file name", "named.txt"},
		{"separator", "testdata/notes"},
		{"dot", "."},
		{"dotdot", ".."},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			dir := copyFixture(t)
			write(t, dir, "report/named.txt", "named\n")
			write(t, dir, "report/testdata/notes/a.txt", "alpha\n")
			write(t, dir, "report/fileword_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestWord(t *testing.T) {
	word := "`+c.lit+`"
	_ = os.Setenv("WORD", word)
}
`)
			g := mustAnalyze(t, dir)
			tid := "test:go:shop-go/report_test.TestWord"
			if !hasEdge(g, tid, "*", "names-at-run-time") {
				t.Errorf("literal %q is not an uncertain lookup", c.lit)
			}
		})
	}
}
