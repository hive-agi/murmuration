package main

import (
	"go/token"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// uncertainEdges: the constructs whose reach no name in the source bounds.
//
// cgo (import "C"), plugin, go:linkname and assembly: the package is bound by
// code that is not in the Go source, so the whole package is uncertain.
//
// Reflect is NOT an uncertain lookup: Go has no lookup of a function or a type
// by name. Reflection reaches only values the program already holds, and
// whoever makes a value names its type. What makes it work is the type's own
// edges: typeShapeEdges links a type to all its methods, promoted ones of
// embedded types included, and to the types of its fields.
func (a *analyzer) uncertainEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		if p == nil || p.TypesInfo == nil {
			continue
		}
		for _, f := range p.Syntax {
			rel := a.rel(a.fset.Position(f.Pos()).Filename)
			for _, imp := range f.Imports {
				ip, err := strconv.Unquote(imp.Path.Value)
				if err != nil {
					continue
				}
				if ip == "C" || ip == "plugin" {
					a.uncertainPackage(path, "the package imports "+imp.Path.Value)
				}
			}
			if strings.Contains(a.text(rel), "//go:linkname") {
				a.uncertainPackage(path, "the package has a go:linkname in "+rel)
			}
		}
		for _, other := range p.OtherFiles {
			if strings.HasSuffix(other, ".s") || strings.HasSuffix(other, ".syso") {
				a.uncertainPackage(path, "the package has the assembly or object file "+a.rel(other))
			}
		}
	}
}

// uncertainPackage marks a package: every subject of it, and the package
// itself, becomes an uncertain lookup and its every test moves.
func (a *analyzer) uncertainPackage(path, why string) {
	a.illTyped[path] = true
	a.uncertain("go:"+path, token.NoPos, why)
}

// scriptFiles are the root files whose change moves everything: the module
// definition, the dependency locks, the vendor tree and the build scripts.
var scriptFiles = []string{
	"go.mod", "go.sum", "go.work", "go.work.sum",
	"vendor/modules.txt",
	"Makefile", "makefile", "GNUmakefile",
}

// triggerEdges: go.mod, go.sum, vendor, the toolchain and the build scripts
// reach the whole module. Each is a file subject with the trigger edge
// "*" -> file:<path>, so a move of one selects every test.
func (a *analyzer) triggerEdges() {
	var rels []string
	for _, name := range scriptFiles {
		if a.fileExists(name) {
			rels = append(rels, name)
		}
	}
	for _, pattern := range []string{"*.mk", "*.sh"} {
		matches, _ := filepath.Glob(filepath.Join(a.root, pattern))
		for _, m := range matches {
			rels = append(rels, a.rel(m))
		}
	}
	for _, rel := range rels {
		if !a.addFileSubject(rel) {
			continue
		}
		a.addEdge(Edge{From: "*", To: "file:" + rel, Kind: "affects-all", On: "body",
			Source: "analysis", Confidence: "inferred"})
	}
}

func (a *analyzer) fileExists(rel string) bool {
	info, err := os.Stat(filepath.Join(a.root, filepath.FromSlash(rel)))
	return err == nil && !info.IsDir()
}
