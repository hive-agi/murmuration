package main

import (
	"go/ast"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// stringPathEdges: a string literal that names an existing file or directory of
// the module makes its owner an uncertain lookup. The string may be handed to a
// library that reads it, and no name in the source says which. It counts when
// the path resolves against the package directory (the working directory of a
// test) or against the module root. A literal that already gave a file edge is
// not uncertain, and import paths and struct tags do not count.
func (a *analyzer) stringPathEdges(paths []string) {
	fileEdges := map[string]map[string]bool{}
	for _, e := range a.edges {
		if e.Kind != "reads-resource" || !strings.HasPrefix(e.To, "file:") {
			continue
		}
		if fileEdges[e.From] == nil {
			fileEdges[e.From] = map[string]bool{}
		}
		fileEdges[e.From][strings.TrimPrefix(e.To, "file:")] = true
	}
	for _, path := range paths {
		p := a.pkgs[path]
		for _, f := range p.Syntax {
			rel := a.rel(a.fset.Position(f.Pos()).Filename)
			skip := skippedLiterals(f)
			ast.Inspect(f, func(n ast.Node) bool {
				lit, ok := n.(*ast.BasicLit)
				if !ok || lit.Kind.String() != "STRING" || skip[lit] {
					return true
				}
				s, err := strconv.Unquote(lit.Value)
				if err != nil || s == "" {
					return true
				}
				target, ok := a.existingPath(p.Dir, s)
				if !ok {
					return true
				}
				owner := a.ownerAt(rel, a.offset(lit.Pos()))
				if owner == "" {
					return true
				}
				if fileEdges[owner][target] {
					return true
				}
				a.addEdge(unresolvedEdge(owner))
				return true
			})
		}
	}
}

// existingPath answers the module-relative path a string names when it exists
// as a file or a directory of the module, relative to the package directory or
// to the module root.
func (a *analyzer) existingPath(dir, s string) (string, bool) {
	for _, base := range []string{dir, a.root} {
		abs := s
		if !filepath.IsAbs(abs) {
			abs = filepath.Join(base, filepath.FromSlash(s))
		}
		if !within(a.root, abs) {
			continue
		}
		if _, err := os.Stat(abs); err != nil {
			continue
		}
		return a.rel(abs), true
	}
	return "", false
}

// skippedLiterals are the string literals that name no file: import paths and
// struct tags.
func skippedLiterals(f *ast.File) map[*ast.BasicLit]bool {
	skip := map[*ast.BasicLit]bool{}
	for _, imp := range f.Imports {
		if imp.Path != nil {
			skip[imp.Path] = true
		}
	}
	ast.Inspect(f, func(n ast.Node) bool {
		st, ok := n.(*ast.StructType)
		if !ok || st.Fields == nil {
			return true
		}
		for _, field := range st.Fields.List {
			if field.Tag != nil {
				skip[field.Tag] = true
			}
		}
		return true
	})
	return skip
}
