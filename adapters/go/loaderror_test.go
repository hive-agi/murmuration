package main

import (
	"path/filepath"
	"strings"
	"testing"
)

const aTest = "import \"testing\"\n\nfunc TestA(t *testing.T) {}\n"

// module writes a module "m" with the given files and answers its directory.
func module(t *testing.T, files map[string]string) string {
	t.Helper()
	dir := t.TempDir()
	write(t, dir, "go.mod", "module m\n\ngo 1.24\n")
	for rel, text := range files {
		write(t, dir, rel, text)
	}
	return dir
}

// brokenModules are modules go test refuses for a package that has test files,
// with what the error has to say.
var brokenModules = map[string]struct {
	files map[string]string
	want  []string
}{
	"two package names, one of them only in the test file": {
		map[string]string{"only/only_test.go": "package only\n\n" + aTest, "only/a.go": "package aaa\n"},
		[]string{"only: ", "found packages"},
	},
	"an embed pattern without a file": {
		map[string]string{"lib/lib_test.go": "package lib\n\n" + aTest,
			"lib/lib.go": "package lib\n\nimport _ \"embed\"\n\n//go:embed gone.txt\nvar Gone string\n"},
		[]string{"lib: ", "gone.txt"},
	},
	"a bad build constraint in the only test file": {
		map[string]string{"lib/lib.go": "package lib\n", "lib/lib_test.go": "//go:build a b\n\npackage lib\n\n" + aTest},
		[]string{"lib: ", "lib_test.go", "go:build"},
	},
	"a test function with a wrong signature": {
		map[string]string{"lib/lib_test.go": "package lib\n\n" + aTest, "lib/z_test.go": "package lib\n\nfunc TestZ() {}\n"},
		[]string{"lib: ", "wrong signature for TestZ"},
	},
	"the test lacks the import of testing": {
		map[string]string{"lib/lib_test.go": "package lib\n\nfunc TestA(t *testing.T) {}\n"},
		[]string{"lib: ", "undefined: testing"},
	},
	"a type error in test files without a test": {
		map[string]string{"lib/lib.go": "package lib\n", "lib/help_test.go": "package lib\n\nvar x int = \"s\"\n"},
		[]string{"lib: ", "lib/help_test.go:3:"},
	},
	"a syntax error": {
		map[string]string{"lib/lib.go": "package lib\n\nfunc {\n", "lib/lib_test.go": "package lib\n\n" + aTest},
		[]string{"lib/lib.go:3:"},
	},
	"a syntax error in a package without tests": {
		map[string]string{"cmd/main.go": "package main\n\nfunc {\n"},
		[]string{"cmd/main.go:3:"},
	},
	"a syntax error in the package clause of the only test file": {
		map[string]string{"lib/lib.go": "package lib\n", "lib/lib_test.go": "packge lib\n\n" + aTest},
		[]string{"lib/lib_test.go:1:"},
	},
}

// A package whose tests cannot be loaded ends the run with an error that names
// it: the tests must not leave the graph without a word.
func TestAPackageWithTestsThatDoesNotLoadIsAnError(t *testing.T) {
	for name, c := range brokenModules {
		t.Run(name, func(t *testing.T) {
			dir := module(t, c.files)
			_, err := analyze(dir, nil)
			if err == nil {
				t.Fatal("no error")
			}
			for _, w := range c.want {
				if !strings.Contains(err.Error(), w) {
					t.Errorf("error %q does not hold %q", err, w)
				}
			}
			if strings.Contains(err.Error(), dir) || strings.Contains(err.Error(), "\n") {
				t.Errorf("error %q: want one line with paths relative to the module", err)
			}
		})
	}
}

// A bracket in the name of the directory is no pattern.
func TestALoadErrorBelowADirectoryWithABracket(t *testing.T) {
	for name, c := range brokenModules {
		t.Run(name, func(t *testing.T) {
			dir := filepath.Join(t.TempDir(), "br[1]")
			write(t, dir, "go.mod", "module m\n\ngo 1.24\n")
			for rel, text := range c.files {
				write(t, dir, rel, text)
			}
			if _, err := analyze(dir, nil); err == nil {
				t.Error("no error")
			}
		})
	}
}

// The old revision is a checkout without the files git ignores, so a package
// there may not load although nothing is wrong: its graph is read as far as it
// goes.
func TestAnOldRevisionThatDoesNotLoadIsReadAsFarAsItGoes(t *testing.T) {
	for name, c := range brokenModules {
		t.Run(name, func(t *testing.T) {
			c.files["ok/ok_test.go"] = "package ok\n\n" + aTest
			g, err := analyzeRevision(module(t, c.files), nil, true)
			if err != nil {
				t.Fatal(err)
			}
			if !hasSubject(g, "test:go:m/ok.TestA") {
				t.Error("the test of the sound package is not in the graph")
			}
		})
	}
}

// What go test itself reports for a selected test is no error here: a type
// error keeps the tests of the package in the graph, always selected, and a
// package without test files is left to go build.
func TestOtherErrorsKeepTheTestsInTheGraph(t *testing.T) {
	dir := module(t, map[string]string{
		"lib/lib.go":      "package lib\n\nvar X int = \"s\"\n",
		"lib/lib_test.go": "package lib\n\n" + aTest,
		"cmd/main.go":     "package main\n\nimport _ \"m/nothere\"\n\nfunc main() {}\n",
		// no build has these
		"never/never_test.go": "//go:build never\n\npackage never\n\n" + aTest,
		"part/part.go":        "package part\n",
		"part/part_test.go":   "//go:build never\n\npackage part\n\n" + aTest,
		"testdata/x_test.go":  "packge\n",
	})
	g := mustAnalyze(t, dir)
	if len(g.Tests) != 1 || g.Tests[0] != "test:go:m/lib.TestA" {
		t.Errorf("tests %v, want TestA", g.Tests)
	}
}

// A function without a body is written in assembly.
func TestAFunctionWithoutABody(t *testing.T) {
	dir := module(t, map[string]string{
		"lib/lib.go": "package lib\n\nfunc Add(a, b int) int\n",
		"lib/add.s":  "",
	})
	if s := subjectByID(t, mustAnalyze(t, dir), "go:m/lib.Add"); s.Body != "" {
		t.Errorf("body %q, want none", s.Body)
	}
}

// go test runs an example only when it ends with an Output comment, also an
// empty one; the others are marked.
func TestAnExampleSaysWhetherItRuns(t *testing.T) {
	dir := module(t, map[string]string{"lib/lib_test.go": "package lib\n\nimport \"fmt\"\n\n" + `func Example() {
	fmt.Println("x")
	// Output: x
}

func Example_unordered() {
	fmt.Println("x")
	// Unordered output: x
}

func Example_empty() {
	// Output:
}

func Example_none() { fmt.Println("x") }

func Example_early() {
	// Output: x
	fmt.Println("x")
	// done
}
`})
	g := mustAnalyze(t, dir)
	for name, want := range map[string]bool{
		"Example": false, "Example_unordered": false, "Example_empty": false,
		"Example_none": true, "Example_early": true,
	} {
		if got := subjectByID(t, g, "test:go:m/lib."+name).CompiledOnly; got != want {
			t.Errorf("%s: compiled only %v, want %v", name, got, want)
		}
	}
}
