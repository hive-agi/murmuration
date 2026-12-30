package main

import (
	"strings"
	"testing"
)

func hasDotGitSubject(g *Graph) []string {
	var ids []string
	for _, s := range g.Subjects {
		if s.ID == "file:.git" || strings.Contains(s.ID, ".git/") || strings.HasPrefix(s.ID, "file:.git/") || strings.HasSuffix(s.ID, "/.git") {
			ids = append(ids, s.ID)
		}
	}
	return ids
}

// TestRuleDotGitNotWalkedQ2: a directory walk leaves out an entry named .git,
// directory or file, and the directory text does not name it. A literal that
// names .git itself is an uncertain lookup.
func TestRuleDotGitNotWalkedQ2(t *testing.T) {
	withGit := func(dir string) {
		write(t, dir, ".git/HEAD", "ref: refs/heads/main\n")
		write(t, dir, ".git/config", "[core]\n")
		write(t, dir, ".git/objects/aa/bb", "x")
	}

	t.Run("bare word naming .git is an uncertain lookup", func(t *testing.T) {
		dir := copyFixture(t)
		withGit(dir)
		write(t, dir, "report/gitword_test.go", `package report_test

import "testing"

var gitName = ".git"

func TestGitName(t *testing.T) {
	if gitName == "" {
		t.Fatal("git")
	}
}
`)
		g := mustAnalyze(t, dir)
		tid := "test:go:shop-go/report_test.TestGitName"
		if !testReaches(g, tid, "*") {
			t.Errorf("TestGitName: a literal naming .git is not an uncertain lookup")
		}
		if ids := hasDotGitSubject(g); len(ids) > 0 {
			t.Errorf("walked into .git: subjects %v", ids)
		}
	})

	t.Run("literal path into .git is an uncertain lookup", func(t *testing.T) {
		dir := copyFixture(t)
		withGit(dir)
		write(t, dir, "report/gitread_test.go", `package report_test

import (
	"os"
	"testing"
)

func TestGitHead(t *testing.T) {
	if _, err := os.ReadFile(".git/HEAD"); err != nil {
		t.Fatal(err)
	}
}
`)
		g := mustAnalyze(t, dir)
		tid := "test:go:shop-go/report_test.TestGitHead"
		if !hasEdge(g, tid, "*", "names-at-run-time") {
			t.Errorf("TestGitHead: a literal reading .git is not an uncertain lookup")
		}
		if ids := hasDotGitSubject(g); len(ids) > 0 {
			t.Errorf("gave .git file subjects: %v", ids)
		}
	})

	t.Run("dir walk leaves out .git directory and does not name it", func(t *testing.T) {
		dir := copyFixture(t)
		write(t, dir, "dataset/a.txt", "alpha\n")
		write(t, dir, "dataset/.git/HEAD", "ref: refs/heads/main\n")
		write(t, dir, "dataset/.git/config", "[core]\n")
		write(t, dir, "report/dataset_test.go", `package report_test

import "testing"

var dataset = "dataset"

func TestDataset(t *testing.T) {
	if dataset == "" {
		t.Fatal("dataset")
	}
}
`)
		g := mustAnalyze(t, dir)
		if ids := hasDotGitSubject(g); len(ids) > 0 {
			t.Errorf("walked into dataset/.git: %v", ids)
		}
		d := subjectByID(t, g, "file:dataset/")
		if strings.Contains(d.Body, ".git") {
			t.Errorf("directory text names .git: %q", d.Body)
		}
		if hasEdge(g, "file:dataset/", "file:dataset/.git/", "reads-resource") {
			t.Errorf("directory has an edge to a .git entry")
		}
	})

	t.Run("dir walk leaves out a file named .git and does not name it", func(t *testing.T) {
		dir := copyFixture(t)
		write(t, dir, "dataset/b.txt", "bravo\n")
		write(t, dir, "dataset/.git", "gitdir: /elsewhere\n")
		write(t, dir, "report/dataset_test.go", `package report_test

import "testing"

var dataset = "dataset"

func TestDataset(t *testing.T) {
	if dataset == "" {
		t.Fatal("dataset")
	}
}
`)
		g := mustAnalyze(t, dir)
		if ids := hasDotGitSubject(g); len(ids) > 0 {
			t.Errorf("walked over a .git file: %v", ids)
		}
		d := subjectByID(t, g, "file:dataset/")
		if strings.Contains(d.Body, ".git") {
			t.Errorf("directory text names .git: %q", d.Body)
		}
	})

	t.Run("embed walk leaves out .git", func(t *testing.T) {
		dir := copyFixture(t)
		withGit(dir)
		write(t, dir, "root.go", "package shopextra\n\nimport _ \"embed\"\n\n//go:embed all:.\nvar All string\n")
		write(t, dir, "root_test.go", `package shopextra

import "testing"

func TestAll(t *testing.T) {
	if All == "" {
		t.Fatal("all")
	}
}
`)
		g := mustAnalyzeBroken(t, dir) // go knows no pattern all:.
		if ids := hasDotGitSubject(g); len(ids) > 0 {
			t.Errorf("embed walked into .git: %v", ids)
		}
	})
}
