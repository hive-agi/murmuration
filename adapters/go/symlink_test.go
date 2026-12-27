package main

import (
	"os"
	"path/filepath"
	"testing"
)

// TestRuleSymlinkPathsAreUncertain: a path that goes through a symbolic link,
// in a literal file read, in an embed pattern or in a directory walk, is an
// uncertain lookup of the owner (S6).
func TestRuleSymlinkPathsAreUncertain(t *testing.T) {
	setup := func(dir string) {
		// a symlinked file read by a literal
		if err := os.Symlink("template.txt", filepath.Join(dir, "report", "link.txt")); err != nil {
			t.Fatal(err)
		}
		write(t, dir, "report/link_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestSymlinkRead(t *testing.T) {
	if _, err := os.ReadFile("link.txt"); err != nil {
		t.Fatal(err)
	}
}
`)
		// a symlinked directory read by a bare name
		if err := os.Symlink("testdata", filepath.Join(dir, "report", "linked")); err != nil {
			t.Fatal(err)
		}
		write(t, dir, "report/dirlink_test.go", `package report_test

import "testing"

var linked = "linked"

func TestSymlinkDir(t *testing.T) {
	if linked == "" {
		t.Fatal("linked")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/report_test.TestSymlinkRead", "*", "names-at-run-time") {
		t.Errorf("a literal read through a symlink is not uncertain")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestSymlinkRead", "file:report/template.txt", "reads-resource") {
		t.Errorf("a literal read through a symlink gave a file edge")
	}
	if !testReaches(g, "test:go:shop-go/report_test.TestSymlinkDir", "*") {
		t.Errorf("a bare directory name through a symlink is not uncertain")
	}
}
