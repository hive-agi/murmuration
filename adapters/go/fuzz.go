package main

import (
	"go/ast"
	"os"
	"path/filepath"
	"strings"
)

// fuzzCorpusEdges: a fuzz target reads testdata/fuzz/<Name>/ of its package
// without a call in the source, so a change of any seed in that corpus runs
// it. Each existing corpus directory becomes a directory subject of the
// directory model and the fuzz test gets a reads-resource edge to it (S5).
// A corpus directory that does not exist gives no edge.
func (a *analyzer) fuzzCorpusEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		for _, f := range p.Syntax {
			rel := a.rel(a.fset.Position(f.Pos()).Filename)
			if !strings.HasSuffix(rel, "_test.go") {
				continue
			}
			for _, d := range f.Decls {
				fd, ok := d.(*ast.FuncDecl)
				if !ok || fd.Recv != nil || !strings.HasPrefix(fd.Name.Name, "Fuzz") {
					continue
				}
				id := "test:go:" + path + "." + fd.Name.Name
				if !a.hasSubjectID(id) {
					continue
				}
				abs := filepath.Join(p.Dir, "testdata", "fuzz", fd.Name.Name)
				info, err := os.Stat(abs)
				if err != nil || !info.IsDir() || !within(a.root, abs) {
					continue
				}
				dir := a.rel(abs) + "/"
				if !a.addDirSubject(dir) {
					a.uncertain(id, fd.Pos(), "its fuzz corpus cannot be read")
					continue
				}
				a.addEdge(Edge{From: id, To: "file:" + dir, Kind: "reads-resource", On: "body",
					Source: "analysis", Confidence: "seen"})
			}
		}
	}
}
