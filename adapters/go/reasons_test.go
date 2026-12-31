package main

import (
	"strings"
	"testing"
)

// TestEveryUncertainLookupHasAReason: whoever reads a plan has to see why a
// test runs on every change, and where, to be able to do something about it.
func TestEveryUncertainLookupHasAReason(t *testing.T) {
	dir := copyFixture(t)
	write(t, dir, "report/reasons.go", `package report

import (
	"os"
	"os/exec"
)

func ReadHere() ([]byte, error) {
	return os.ReadFile("go.mod")
}

func Start() error {
	return exec.Command("true").Run()
}
`)
	write(t, dir, "report/reasons_test.go", `package report_test

import (
	"os"
	"testing"
)

var path = "x"

func TestComputed(t *testing.T) {
	_, _ = os.ReadFile(path + "y")
	_, _ = os.ReadDir("..")
	_, _ = os.ReadFile("not-there.txt")
	read := os.ReadFile
	_ = read
}

func TestNamesAPath(t *testing.T) {
	_ = os.Setenv("RECEIPT", "testdata/receipt.txt")
}
`)
	write(t, dir, "linked/linked.go", "package linked\n\nimport \"plugin\"\n\nvar P *plugin.Plugin\n")
	g := mustAnalyze(t, dir)

	for id, want := range map[string][]string{
		"go:shop-go/report.ReadHere": {"os.ReadFile outside a test file, report/reasons.go:9"},
		"go:shop-go/report.Start":    {"os/exec.Command, report/reasons.go:13", "os/exec.Run, report/reasons.go:13"},
		"test:go:shop-go/report_test.TestComputed": {
			"os.ReadDir of \"..\", which is the whole module, report/reasons_test.go:12",
			"os.ReadFile of \"not-there.txt\", which cannot be read, report/reasons_test.go:13",
			"os.ReadFile of a computed path, report/reasons_test.go:11",
			"os.ReadFile used as a value, report/reasons_test.go:14",
		},
		"test:go:shop-go/report_test.TestNamesAPath": {
			"names the path \"testdata/receipt.txt\", report/reasons_test.go:19"},
		"go:shop-go/linked":   {"the package imports \"plugin\""},
		"go:shop-go/linked.P": {"the package imports \"plugin\""},
	} {
		if got := g.Uncertain[id]; strings.Join(got, "\n") != strings.Join(want, "\n") {
			t.Errorf("%s:\n got %q\nwant %q", id, got, want)
		}
	}

	uncertain := map[string]bool{}
	for _, e := range g.Edges {
		if e.To == "*" {
			uncertain[e.From] = true
			if len(g.Uncertain[e.From]) == 0 {
				t.Errorf("%s runs on every change and says no reason", e.From)
			}
		}
	}
	for id := range g.Uncertain {
		if !uncertain[id] {
			t.Errorf("%s has a reason and no edge to *", id)
		}
	}
}
