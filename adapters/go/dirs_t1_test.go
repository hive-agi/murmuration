package main

import (
	"os"
	"path/filepath"
	"testing"
)

// TestRuleFailedDirStaysFailedT1: a directory whose walk fails must fail for
// every caller, and no half-built directory or file subject may remain. One
// unreadable file beneath a directory makes the directory itself failed: the
// first test that names it reaches "*", and the second test gets "*" too, not
// an edge to a half-built directory subject.
func TestRuleFailedDirStaysFailedT1(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("running as root: permissions do not block reads")
	}
	dir := copyFixture(t)
	write(t, dir, "report/locked/aaa.txt", "aaa\n")
	write(t, dir, "report/locked/secret.txt", "secret\n")
	write(t, dir, "report/dira_test.go", `package report_test

import "testing"

func TestDirA(t *testing.T) {
	name := "locked"
	if name == "" {
		t.Fatal("name")
	}
}
`)
	write(t, dir, "report/dirb_test.go", `package report_test

import "testing"

func TestDirB(t *testing.T) {
	name := "locked"
	if name == "" {
		t.Fatal("name")
	}
}
`)
	secret := filepath.Join(dir, "report", "locked", "secret.txt")
	if err := os.Chmod(secret, 0o000); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(secret, 0o644)

	g := mustAnalyze(t, dir)
	for _, id := range []string{
		"test:go:shop-go/report_test.TestDirA",
		"test:go:shop-go/report_test.TestDirB",
	} {
		if !testReaches(g, id, "*") {
			t.Errorf("%s does not reach * although its directory cannot be read", id)
		}
		if hasEdge(g, id, "file:report/locked/", "reads-resource") {
			t.Errorf("%s has an edge to the failed directory subject", id)
		}
	}
	if hasSubject(g, "file:report/locked/") {
		t.Errorf("a half-built directory subject remained")
	}
	if hasSubject(g, "file:report/locked/aaa.txt") {
		t.Errorf("a half-built file subject remained")
	}
}
