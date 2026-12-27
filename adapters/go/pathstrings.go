package main

import (
	"go/ast"
	"go/token"
	"go/types"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"golang.org/x/tools/go/packages"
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
			skip := a.skippedLiterals(p, f)
			ast.Inspect(f, func(n ast.Node) bool {
				lit, ok := n.(*ast.BasicLit)
				if !ok || lit.Kind.String() != "STRING" || skip[lit] {
					return true
				}
				if a.isKeyLiteral(p, lit) {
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

// nonPathPackages are the packages whose functions take a pattern, a separator
// or a message, not a path: a literal handed to one of them is not a path
// string.
var nonPathPackages = map[string]bool{
	"strings": true,
	"bytes":   true,
	"strconv": true,
	"unicode": true,
	"regexp":  true,
	"errors":  true,
	"fmt":     true,
}

// skippedLiterals are the string literals that name no file: import paths,
// struct tags, a direct argument of a function or method of the string
// packages (fmt.Errorf included), and an operand of a comparison or of a case
// clause.
func (a *analyzer) skippedLiterals(p *packages.Package, f *ast.File) map[*ast.BasicLit]bool {
	skip := map[*ast.BasicLit]bool{}
	for _, imp := range f.Imports {
		if imp.Path != nil {
			skip[imp.Path] = true
		}
	}
	mark := func(e ast.Expr) {
		if lit, ok := e.(*ast.BasicLit); ok {
			skip[lit] = true
		}
	}
	markBareDot := func(e ast.Expr) {
		lit, ok := unparen(e).(*ast.BasicLit)
		if !ok || lit.Kind.String() != "STRING" {
			return
		}
		if s, err := strconv.Unquote(lit.Value); err == nil && s == "." {
			skip[lit] = true
		}
	}
	ast.Inspect(f, func(n ast.Node) bool {
		switch x := n.(type) {
		case *ast.StructType:
			if x.Fields != nil {
				for _, field := range x.Fields.List {
					if field.Tag != nil {
						skip[field.Tag] = true
					}
				}
			}
		case *ast.CallExpr:
			if !a.nonPathFunc(p, x.Fun) {
				return true
			}
			for _, arg := range x.Args {
				mark(unparen(arg))
			}
		case *ast.BinaryExpr:
			switch x.Op {
			case token.EQL, token.NEQ, token.LSS, token.LEQ, token.GTR, token.GEQ:
				mark(x.X)
				mark(x.Y)
			case token.ADD:
				// a bare "." that is an operand of + is a key separator:
				// schema + "." + table
				markBareDot(x.X)
				markBareDot(x.Y)
			}
		case *ast.CaseClause:
			for _, e := range x.List {
				mark(e)
			}
		}
		return true
	})
	return skip
}

// isKeyLiteral: a constant or literal whose type is a named string type
// declared in this module is a key, not a path (const Target Target = "test").
// A bare "." that is an operand of + is a key separator (schema + "." +
// table); skippedLiterals marks those.
func (a *analyzer) isKeyLiteral(p *packages.Package, lit *ast.BasicLit) bool {
	tv, ok := p.TypesInfo.Types[lit]
	if !ok {
		return false
	}
	return a.isModuleNamedString(tv.Type)
}

// isModuleNamedString: is this type a named string type declared in a package
// of this module?
func (a *analyzer) isModuleNamedString(t types.Type) bool {
	n, ok := types.Unalias(t).(*types.Named)
	if !ok {
		return false
	}
	pkg := n.Obj().Pkg()
	if pkg == nil || !a.isProject(pkg.Path()) {
		return false
	}
	basic, ok := n.Underlying().(*types.Basic)
	return ok && basic.Kind() == types.String
}

// nonPathFunc: does the expression name a function or a method of one of the
// string packages?
func (a *analyzer) nonPathFunc(p *packages.Package, fun ast.Expr) bool {
	var obj types.Object
	switch x := unparen(fun).(type) {
	case *ast.SelectorExpr:
		obj = p.TypesInfo.Uses[x.Sel]
	case *ast.Ident:
		obj = p.TypesInfo.Uses[x]
	}
	fn, ok := obj.(*types.Func)
	if !ok {
		return false
	}
	if fn.Pkg() == nil {
		return false
	}
	return nonPathPackages[fn.Pkg().Path()]
}
