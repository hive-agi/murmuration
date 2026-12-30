package main

import (
	"errors"
	"fmt"
	"go/ast"
	"os"
	"path/filepath"
	"strings"

	"golang.org/x/tools/go/packages"
)

// loadError is the error of a module whose graph would lack tests, or nil:
//
//   - a file with a syntax error;
//   - a package with test files that go list cannot load, its generated test
//     main included: go/packages may leave files of it out;
//   - a package with test files that does not compile and has no test in the
//     graph: with one, that test is always selected and go test reports the
//     error itself.
//
// Every other package with an error is found by go build.
func (a *analyzer) loadError(loaded []*packages.Package) error {
	hasTest := map[string]bool{}
	for _, s := range a.subjects {
		if s.Kind == "test" {
			hasTest[s.Module] = true
		}
	}
	var found []string
	seen := map[string]bool{}
	for _, p := range loaded {
		if !within(a.root, p.Dir) {
			continue
		}
		binary := testBinary(strings.TrimSuffix(p.PkgPath, ".test")) + ".test"
		for _, e := range p.Errors {
			switch {
			case e.Kind == packages.ParseError:
			case !hasTestFiles(p.Dir):
				continue
			case doesNotCompile(e) && hasTest[binary]:
				continue
			}
			if text := a.errorText(p, e); !seen[text] {
				seen[text] = true
				found = append(found, text)
			}
		}
	}
	switch len(found) {
	case 0:
		return nil
	case 1:
		return errors.New(found[0])
	}
	return fmt.Errorf("%s (and %d more)", found[0], len(found)-1)
}

// doesNotCompile: a type error, or what the compiler said when go list built
// the package, which starts with "# <package>".
func doesNotCompile(e packages.Error) bool {
	return e.Kind == packages.TypeError || strings.HasPrefix(e.Msg, "# ")
}

func hasTestFiles(dir string) bool {
	// not filepath.Glob: the directory itself may have a bracket in its name
	entries, _ := os.ReadDir(dir)
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), "_test.go") {
			return true
		}
	}
	return false
}

// errorText is one line: the directory of the package, the position and the
// message, with paths relative to the root.
func (a *analyzer) errorText(p *packages.Package, e packages.Error) string {
	text := e.Msg
	if e.Pos != "" && e.Pos != "-" {
		text = e.Pos + ": " + text
	}
	for _, root := range []string{a.root, realPath(a.root)} {
		text = strings.ReplaceAll(text, root+string(filepath.Separator), "")
		text = strings.ReplaceAll(text, root, ".")
	}
	return "cannot load the package in " + a.rel(p.Dir) + ": " + strings.Join(strings.Fields(text), " ")
}

func realPath(path string) string {
	if real, err := filepath.EvalSymlinks(path); err == nil {
		return real
	}
	return path
}

// dropUnplaced leaves out the files without a package clause: they have no
// position and no declaration.
func dropUnplaced(files []*ast.File) []*ast.File {
	kept := make([]*ast.File, 0, len(files))
	for _, f := range files {
		if f.Package.IsValid() {
			kept = append(kept, f)
		}
	}
	return kept
}
