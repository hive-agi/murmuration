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
//
// A bare word (no separator, not "." and not "..") that names only directories
// is no uncertain lookup (R22): it reads what is beneath those directories, in
// the package directory AND in the module root, every match used. Each match
// is a file subject "file:<dir>/" with reads-resource edges to the files
// directly beneath it, one directory subject per level, so the number of edges
// stays linear. A bare word that names any file stays uncertain.
//
// A literal that goes nowhere but into the path of a known reader, a comparison
// or a message is no lookup of its own: the reader answers for it.
func (a *analyzer) stringPathEdges(paths []string, v *values) {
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
				owners := a.ownersAt(rel, a.offset(lit.Pos()))
				if len(owners) == 0 {
					return true
				}
				if namesDotGit(s) {
					for _, owner := range owners {
						a.uncertain(owner, lit.Pos(), "names "+strconv.Quote(s))
					}
					return true
				}
				if _, ok := a.existingPath(p.Dir, s); !ok {
					return true
				}
				if at := v.places[a.fset.File(lit.Pos())]; at != nil && v.harmless(at, lit, nil, map[visit]bool{}) {
					return true
				}
				if isBareWord(s) {
					dirs, onlyDirs, ok := a.bareDirMatches(p.Dir, s)
					if ok && onlyDirs {
						for _, owner := range owners {
							want := fileEdges[owner]
							covered := len(dirs) > 0
							for _, d := range dirs {
								if want == nil || !want[d] {
									covered = false
									break
								}
							}
							if covered {
								continue
							}
							for _, d := range dirs {
								if !a.addDirSubject(d) {
									a.uncertain(owner, lit.Pos(), "names the directory "+strconv.Quote(d)+", which cannot be read")
									continue
								}
								a.addEdge(Edge{From: owner, To: "file:" + d, Kind: "reads-resource",
									On: "body", Source: "analysis", Confidence: "seen"})
							}
						}
						return true
					}
				}
				target, ok := a.existingPath(p.Dir, s)
				if !ok {
					return true
				}
				for _, owner := range owners {
					if fileEdges[owner][target] {
						continue
					}
					a.uncertain(owner, lit.Pos(), "names the path "+strconv.Quote(s))
				}
				return true
			})
		}
	}
}

// namesDotGit: does any path component equal .git? A literal that names .git
// itself is an uncertain lookup (Q2).
func namesDotGit(s string) bool {
	for _, part := range strings.Split(filepath.ToSlash(s), "/") {
		if part == ".git" {
			return true
		}
	}
	return false
}

// isBareWord: a string is one bare word: no slash, no backslash, not "." and
// not "..".
func isBareWord(s string) bool {
	return s != "" && s != "." && s != ".." && !strings.ContainsAny(s, "/\\")
}

// bareDirMatches looks a bare word up against the package directory and the
// module root. It answers the module-relative directory subjects ("<dir>/") of
// every match, whether every match is a directory (a match that is a file makes
// the literal uncertain), and ok=false when a directory cannot be read. It
// answers no matches with onlyDirs true when the word names nothing; the
// caller then treats the literal through the existing-path rule.
func (a *analyzer) bareDirMatches(pkgDir, s string) ([]string, bool, bool) {
	var dirs []string
	seen := map[string]bool{}
	for _, base := range []string{pkgDir, a.root} {
		abs := filepath.Join(base, s)
		if !within(a.root, abs) {
			continue
		}
		info, err := os.Stat(abs)
		if err != nil {
			if os.IsNotExist(err) {
				continue
			}
			return nil, false, false
		}
		if !info.IsDir() {
			return nil, false, true
		}
		// a directory that goes through a symbolic link is uncertain (S6)
		if a.goesThroughSymlink(abs) {
			return nil, false, true
		}
		rel := a.rel(abs) + "/"
		if !seen[rel] {
			seen[rel] = true
			dirs = append(dirs, rel)
		}
	}
	return dirs, true, true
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
// struct tags, a direct argument of a function or method whose result carries
// no text (T3), and an operand of a comparison or of a case clause. A call
// returning a string, []byte, []string or any type holding them can pass the
// literal on, so it does not hide the literal.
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
			// Q9: by argument position some arguments of strings and bytes
			// can never be a path, whatever the call returns
			for _, i := range nonPathArgPositions(p, x.Fun, len(x.Args)) {
				if i < len(x.Args) {
					markTextSlot(p, x.Args[i], skip)
				}
			}
			// Q9b: WriteString(".") on a strings.Builder or a bytes.Buffer is a
			// piece of a longer text, like an operand of +; any other literal
			// keeps the rule of T3
			if isDotWriteString(p, x) {
				mark(unparen(x.Args[0]))
				return true
			}
			if !a.nonPathFunc(p, x.Fun) || a.callCarriesText(p, x) {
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

// callCarriesText answers whether the result of a call can carry text: a
// string, a []byte, a []string or any type that holds them (T3). A call whose
// result carries text may hand the literal to a library that reads it, so it
// hides no literal.
func (a *analyzer) callCarriesText(p *packages.Package, call *ast.CallExpr) bool {
	tv, ok := p.TypesInfo.Types[call]
	if !ok || tv.Type == nil {
		return true
	}
	return typeCarriesText(tv.Type, map[types.Type]bool{})
}

// typeCarriesText is the structural test of "carries no text": a string, a
// byte slice, a string slice, or a composite or named type that holds one.
// An interface, a function or an unknown shape counts as carrying text, the
// safe side.
func typeCarriesText(t types.Type, seen map[types.Type]bool) bool {
	t = types.Unalias(t)
	if t == nil {
		return true
	}
	if seen[t] {
		return false
	}
	seen[t] = true
	switch x := t.(type) {
	case *types.Basic:
		return x.Kind() == types.String || x.Kind() == types.UntypedString
	case *types.Slice:
		if isByteType(x.Elem()) {
			return true
		}
		return typeCarriesText(x.Elem(), seen)
	case *types.Array:
		if isByteType(x.Elem()) {
			return true
		}
		return typeCarriesText(x.Elem(), seen)
	case *types.Map:
		return typeCarriesText(x.Key(), seen) || typeCarriesText(x.Elem(), seen)
	case *types.Pointer:
		return typeCarriesText(x.Elem(), seen)
	case *types.Chan:
		return typeCarriesText(x.Elem(), seen)
	case *types.Named:
		return typeCarriesText(x.Underlying(), seen)
	case *types.Struct:
		for i := 0; i < x.NumFields(); i++ {
			if typeCarriesText(x.Field(i).Type(), seen) {
				return true
			}
		}
		return false
	case *types.Tuple:
		for i := 0; i < x.Len(); i++ {
			if typeCarriesText(x.At(i).Type(), seen) {
				return true
			}
		}
		return false
	}
	return true
}

// isByteType answers whether a type is a byte (uint8), the element of a byte
// slice or array, which carries text too.
func isByteType(t types.Type) bool {
	b, ok := types.Unalias(t).(*types.Basic)
	return ok && b.Kind() == types.Uint8
}

// isKeyLiteral: a literal whose type is a named string type declared in this
// module may hide a bare word only (const Target Target = "test"), never a
// literal with a separator that names an existing path (T3).
func (a *analyzer) isKeyLiteral(p *packages.Package, lit *ast.BasicLit) bool {
	tv, ok := p.TypesInfo.Types[lit]
	if !ok || !a.isModuleNamedString(tv.Type) {
		return false
	}
	s, err := strconv.Unquote(lit.Value)
	if err != nil {
		return false
	}
	return isBareWord(s)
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
