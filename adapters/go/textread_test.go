package main

import (
	"os"
	"path/filepath"
	"testing"
)

// TestRuleTextReadError: an unreadable .go file in analyzer.text records the
// error; the analyzer never goes on with an empty text (S8).
func TestRuleTextReadError(t *testing.T) {
	dir := t.TempDir()
	write(t, dir, "a.go", "package a\n")
	a := &analyzer{root: dir, texts: map[string]string{}}
	if got := a.text("a.go"); got != "package a\n" || a.textErr != nil {
		t.Fatalf("a readable file: text %q, err %v", got, a.textErr)
	}
	p := filepath.Join(dir, "locked.go")
	if err := os.WriteFile(p, []byte("package a\n"), 0o000); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(p, 0o644)
	if os.Geteuid() == 0 {
		t.Skip("running as root: permissions do not block reads")
	}
	if got := a.text("locked.go"); got != "" || a.textErr == nil {
		t.Errorf("an unreadable .go file: text %q, err %v, want an error", got, a.textErr)
	}
}

// TestRuleEmbedWalkErrorIsUncertain: an error in the walk of an embedded
// directory makes the owner uncertain (S8).
func TestRuleEmbedWalkErrorIsUncertain(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/embeded/ok.txt", "ok\n")
		write(t, dir, "report/embeddirtest.go", `package report

import _ "embed"

//go:embed embeded
var EmbedDir string
`)
		locked := filepath.Join(dir, "report", "embeded", "private")
		if err := os.MkdirAll(locked, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(locked, "secret.txt"), []byte("s"), 0o644); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(locked, 0o000); err != nil {
			t.Fatal(err)
		}
	}
	if os.Geteuid() == 0 {
		t.Skip("running as root: permissions do not block reads")
	}
	dir := copyFixture(t)
	setup(dir)
	defer os.Chmod(filepath.Join(dir, "report", "embeded", "private"), 0o755)
	g := mustAnalyzeBroken(t, dir) // go cannot read the directory either
	if !hasEdge(g, "go:shop-go/report.EmbedDir", "*", "names-at-run-time") {
		t.Errorf("an embed directory walk error did not make its owner uncertain")
	}
}
