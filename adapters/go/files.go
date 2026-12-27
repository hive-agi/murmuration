package main

import (
	"go/ast"
	"go/types"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"golang.org/x/tools/go/packages"
)

// fileReaders are the standard library functions that read a named file or a
// directory. A literal path is an edge to that file; a computed path, a
// directory read, a walk or a glob is an uncertain lookup of the owner, so
// the test always runs.
var fileReaders = map[string]readerKind{
	"os.ReadFile":           fileReader,
	"os.Open":               fileReader,
	"os.OpenFile":           fileReader,
	"os.Create":             fileReader,
	"os.Stat":               fileReader,
	"os.Lstat":              fileReader,
	"os.Remove":             fileReader,
	"os.RemoveAll":          fileReader,
	"os.Chdir":              fileReader,
	"os.DirFS":              fileReader,
	"os.ReadDir":            dirReader,
	"io/ioutil.ReadFile":    fileReader,
	"io/ioutil.ReadDir":     dirReader,
	"path/filepath.Walk":    walker,
	"path/filepath.WalkDir": walker,
	"path/filepath.Glob":    walker,
}

type readerKind int

const (
	fileReader readerKind = iota
	dirReader
	walker
)

// sourceParsers are the packages whose use in a test makes what the test reads
// unbounded: the test can parse any source file of the repository.
var sourceParsers = map[string]bool{
	"go/parser":   true,
	"go/packages": true,
	"go/ast":      true,
}

// fileReadEdges records the files a call reads, and the calls whose target is
// uncertain.
func (a *analyzer) fileReadEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		for _, f := range p.Syntax {
			rel := a.rel(a.fset.Position(f.Pos()).Filename)
			ast.Inspect(f, func(n ast.Node) bool {
				if call, ok := n.(*ast.CallExpr); ok {
					a.callFileEdges(p, rel, p.Dir, call)
				}
				return true
			})
		}
		a.sourceParserEdges(path)
	}
}

func (a *analyzer) callFileEdges(p *packages.Package, rel, dir string, call *ast.CallExpr) {
	sel, ok := call.Fun.(*ast.SelectorExpr)
	if !ok {
		return
	}
	obj, ok := p.TypesInfo.Uses[sel.Sel].(*types.Func)
	if !ok || obj.Pkg() == nil {
		return
	}
	kind, known := fileReaders[obj.Pkg().Path()+"."+obj.Name()]
	if !known {
		return
	}
	owner := a.ownerAt(rel, a.offset(call.Pos()))
	if owner == "" {
		return
	}
	if kind != fileReader {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	if len(call.Args) == 0 {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	lit, ok := stringLit(call.Args[0])
	if !ok {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	a.fileEdge(owner, dir, lit)
}

func stringLit(e ast.Expr) (string, bool) {
	lit, ok := e.(*ast.BasicLit)
	if !ok || lit.Kind.String() != "STRING" {
		return "", false
	}
	s, err := strconv.Unquote(lit.Value)
	if err != nil {
		return "", false
	}
	return s, true
}

// fileEdge records that owner reads the file at path, relative to dir (the
// package directory, which is the working directory of a test). A path outside
// the module, or one that is not there, is unresolved.
func (a *analyzer) fileEdge(owner, dir, path string) {
	abs := path
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(dir, path)
	}
	if !within(a.root, abs) {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	rel := a.rel(abs)
	if !a.addFileSubject(rel) {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	a.addEdge(Edge{From: owner, To: "file:" + rel, Kind: "reads-resource", On: "body",
		Source: "analysis", Confidence: "seen"})
}

// addFileSubject adds a file subject once, its body the file's text; it
// answers false when the file cannot be read.
func (a *analyzer) addFileSubject(rel string) bool {
	if a.fileSubjects[rel] {
		return true
	}
	abs := filepath.Join(a.root, filepath.FromSlash(rel))
	info, err := os.Stat(abs)
	if err != nil || info.IsDir() {
		return false
	}
	a.fileSubjects[rel] = true
	a.subjects = append(a.subjects, Subject{
		ID: "file:" + rel, Kind: "file", Lang: lang, File: rel,
		Interface: "", Body: a.text(rel),
	})
	return true
}

// sourceParserEdges: a test package that parses Go source reads files no name
// in the test bounds, so every test of the package is always selected.
func (a *analyzer) sourceParserEdges(pkgPath string) {
	p := a.pkgs[pkgPath]
	parses := false
	for imp := range p.Imports {
		if sourceParsers[imp] {
			parses = true
			break
		}
	}
	if !parses {
		return
	}
	for _, t := range a.tests {
		if testPackage(t) == pkgPath {
			a.addEdge(unresolvedEdge(t))
		}
	}
}

// embedEdges: a go:embed variable reads the files its patterns name; a pattern
// that names a directory embeds every file the directory holds. A pattern that
// matches nothing makes the variable uncertain.
func (a *analyzer) embedEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		for _, f := range p.Syntax {
			for _, d := range f.Decls {
				gd, ok := d.(*ast.GenDecl)
				if !ok || gd.Doc == nil {
					continue
				}
				var patterns []string
				for _, c := range gd.Doc.List {
					if t, found := strings.CutPrefix(c.Text, "//go:embed"); found {
						patterns = append(patterns, strings.Fields(t)...)
					}
				}
				if len(patterns) == 0 {
					continue
				}
				for _, spec := range gd.Specs {
					vs, ok := spec.(*ast.ValueSpec)
					if !ok || len(vs.Names) == 0 {
						continue
					}
					for _, nm := range vs.Names {
						owner := "go:" + path + "." + nm.Name
						if !a.hasSubjectID(owner) {
							continue
						}
						for _, pat := range patterns {
							a.embedPatternEdges(owner, p.Dir, pat)
						}
					}
				}
			}
		}
	}
}

func (a *analyzer) embedPatternEdges(owner, dir, pattern string) {
	pat := strings.TrimPrefix(pattern, "all:")
	abs := pat
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(dir, pat)
	}
	matches, err := filepath.Glob(abs)
	if err != nil || len(matches) == 0 {
		a.addEdge(unresolvedEdge(owner))
		return
	}
	var files []string
	for _, m := range matches {
		info, err := os.Stat(m)
		if err != nil {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
		if !info.IsDir() {
			files = append(files, m)
			continue
		}
		var sub []string
		_ = filepath.Walk(m, func(p string, fi os.FileInfo, err error) error {
			if err == nil && fi != nil && !fi.IsDir() {
				sub = append(sub, p)
			}
			return nil
		})
		files = append(files, sub...)
	}
	for _, f := range files {
		if !within(a.root, f) {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
		rel := a.rel(f)
		if !a.addFileSubject(rel) {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
		a.addEdge(Edge{From: owner, To: "file:" + rel, Kind: "reads-resource", On: "body",
			Source: "analysis", Confidence: "seen"})
	}
}

func (a *analyzer) hasSubjectID(id string) bool {
	for _, s := range a.subjects {
		if s.ID == id {
			return true
		}
	}
	return false
}
