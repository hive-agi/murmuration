package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"go/ast"
	"go/types"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// errSymlink stops a directory walk at a symbolic link: a path through a link
// is an uncertain lookup of the owner (S6).
var errSymlink = errors.New("symbolic link in directory walk")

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

// fileReadEdges follows every reader function by use, not only by call: a
// reader used as a value, as an argument, through a dot import or in any
// other form names files the source does not bound, so its owner is an
// uncertain lookup. Only a direct call with a literal path, whose owner is in
// a _test.go file, gives a file edge: a relative path in a non-test file
// resolves in the directory of the test that runs, which is not this one.
// A package or its external test package that changes the working directory
// makes every literal read of the binary uncertain.
func (a *analyzer) fileReadEdges(paths []string) {
	chdir := a.chdirBinaries(paths)
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		direct := map[*ast.Ident]*ast.CallExpr{}
		for _, f := range p.Syntax {
			ast.Inspect(f, func(n ast.Node) bool {
				call, ok := n.(*ast.CallExpr)
				if !ok {
					return true
				}
				switch fun := unparen(call.Fun).(type) {
				case *ast.Ident:
					direct[fun] = call
				case *ast.SelectorExpr:
					direct[fun.Sel] = call
				}
				return true
			})
		}
		for ident, obj := range p.TypesInfo.Uses {
			fn, ok := obj.(*types.Func)
			if !ok || fn.Pkg() == nil {
				continue
			}
			kind, known := fileReaders[fn.Pkg().Path()+"."+fn.Name()]
			if !known {
				continue
			}
			pos := a.fset.Position(ident.Pos())
			rel := a.rel(pos.Filename)
			owners := a.ownersAt(rel, pos.Offset)
			if len(owners) == 0 {
				continue
			}
			call, isCall := direct[ident]
			if kind != fileReader || !isCall || !strings.HasSuffix(rel, "_test.go") || chdir[testBinary(path)] {
				for _, owner := range owners {
					a.addEdge(unresolvedEdge(owner))
				}
				continue
			}
			if len(call.Args) == 0 {
				for _, owner := range owners {
					a.addEdge(unresolvedEdge(owner))
				}
				continue
			}
			lit, ok := stringLit(call.Args[0])
			if !ok {
				for _, owner := range owners {
					a.addEdge(unresolvedEdge(owner))
				}
				continue
			}
			for _, owner := range owners {
				a.fileEdge(owner, p.Dir, lit)
			}
		}
	}
}

// unparen strips the parentheses around an expression.
func unparen(e ast.Expr) ast.Expr {
	for {
		p, ok := e.(*ast.ParenExpr)
		if !ok {
			return e
		}
		e = p.X
	}
}

// chdirBinaries answers the test binaries that change the working directory:
// os.Chdir, testing's Chdir, os.File.Chdir, syscall.Chdir, syscall.Fchdir and
// the same two of golang.org/x/sys/unix in ANY package of the module that is in
// the binary, the test's own package, its external test package and its
// dependencies included (S2, T2). The binary of a package path is the set of
// module packages in its test binary, the same set bounds names.
func (a *analyzer) chdirBinaries(paths []string) map[string]bool {
	chdirPackages := map[string]bool{}
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		for _, obj := range p.TypesInfo.Uses {
			fn, ok := obj.(*types.Func)
			if !ok || fn.Pkg() == nil {
				continue
			}
			if fn.Name() == "Chdir" || fn.Name() == "Fchdir" {
				switch fn.Pkg().Path() {
				case "os", "testing", "syscall", "golang.org/x/sys/unix":
					chdirPackages[testBinary(path)] = true
				}
			}
		}
	}
	if len(chdirPackages) == 0 {
		return map[string]bool{}
	}
	// the module packages in each test binary, from the bounds lists
	out := map[string]bool{}
	for base := range chdirPackages {
		out[base] = true
	}
	for binary, list := range a.bounds {
		base := strings.TrimSuffix(binary, ".test")
		if out[base] {
			continue
		}
		for _, member := range list {
			if chdirPackages[testBinary(member)] {
				out[base] = true
				break
			}
		}
	}
	// a test binary without a bounds key (R23) cannot be told which packages
	// it holds, and any package of the module uses Chdir: mark it too (S11)
	for _, path := range paths {
		base := testBinary(path)
		if _, ok := a.bounds[base+".test"]; !ok {
			out[base] = true
		}
	}
	return out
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
// the module, one that is not there, or one that goes through a symbolic link
// is unresolved (S6).
func (a *analyzer) fileEdge(owner, dir, path string) {
	abs := path
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(dir, path)
	}
	if !within(a.root, abs) || a.goesThroughSymlink(abs) {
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

// goesThroughSymlink answers whether abs, or any directory on the way from the
// module root to it, is a symbolic link (S6): a path that goes through a link
// names something the source does not bound, so it is an uncertain lookup.
func (a *analyzer) goesThroughSymlink(abs string) bool {
	rel, err := filepath.Rel(a.root, abs)
	if err != nil || strings.HasPrefix(rel, "..") {
		return true
	}
	cur := a.root
	for _, part := range strings.Split(filepath.ToSlash(rel), "/") {
		if part == "" || part == "." {
			continue
		}
		cur = filepath.Join(cur, part)
		info, err := os.Lstat(cur)
		if err != nil {
			return false
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return true
		}
	}
	return false
}

// addFileSubject adds a file subject once; it answers false when the file
// cannot be read. Its Body is a SHA-256 hex of the bytes, not the text: a file
// whose content is not valid UTF-8 would lose bytes in the JSON, and any
// change of any byte moves the subject.
func (a *analyzer) addFileSubject(rel string) bool {
	if a.fileSubjects[rel] {
		return true
	}
	body, ok := a.readFileBody(rel)
	if !ok {
		return false
	}
	a.addFileSubjectBody(rel, body)
	return true
}

// readFileBody answers the SHA-256 hex of a file's bytes, or false when the
// file is absent, a directory, or cannot be read.
func (a *analyzer) readFileBody(rel string) (string, bool) {
	abs := filepath.Join(a.root, filepath.FromSlash(rel))
	info, err := os.Stat(abs)
	if err != nil || info.IsDir() {
		return "", false
	}
	data, err := os.ReadFile(abs)
	if err != nil {
		return "", false
	}
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:]), true
}

// addFileSubjectBody records a file subject with a body already read by
// readFileBody.
func (a *analyzer) addFileSubjectBody(rel, body string) {
	if a.fileSubjects[rel] {
		return
	}
	a.fileSubjects[rel] = true
	a.subjects = append(a.subjects, Subject{
		ID: "file:" + rel, Kind: "file", Lang: lang, File: rel,
		Interface: "", Body: body,
	})
	a.subjectIDs["file:"+rel] = true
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
				if !ok {
					continue
				}
				for _, spec := range gd.Specs {
					vs, ok := spec.(*ast.ValueSpec)
					if !ok || len(vs.Names) == 0 {
						continue
					}
					// a go:embed directive sits on the ValueSpec's Doc in a
					// var block, and on the GenDecl's Doc for an ungrouped
					// declaration (S1)
					patterns := embedPatterns(vs.Doc, gd.Doc)
					if len(patterns) == 0 {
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

// embedPatterns reads the go:embed patterns of a var specification: its own
// doc comment first, then the GenDecl's doc comment for a declaration that is
// not grouped (where the directive sits above the var keyword).
func embedPatterns(docs ...*ast.CommentGroup) []string {
	var patterns []string
	for _, doc := range docs {
		if doc == nil {
			continue
		}
		for _, c := range doc.List {
			if t, found := strings.CutPrefix(c.Text, "//go:embed"); found {
				patterns = append(patterns, strings.Fields(t)...)
			}
		}
	}
	return patterns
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
		if a.goesThroughSymlink(m) {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
		info, err := os.Stat(m)
		if err != nil {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
		if !info.IsDir() {
			files = append(files, m)
			continue
		}
		// a directory walk that fails makes the owner uncertain (S8)
		var sub []string
		walkErr := filepath.Walk(m, func(p string, fi os.FileInfo, err error) error {
			if err != nil {
				return err
			}
			if fi.Mode()&os.ModeSymlink != 0 {
				return errSymlink
			}
			// Q2: the walk leaves out an entry named .git, directory or file
			if fi.Name() == ".git" {
				if fi.IsDir() {
					return filepath.SkipDir
				}
				return nil
			}
			if fi != nil && !fi.IsDir() {
				sub = append(sub, p)
			}
			return nil
		})
		if walkErr != nil {
			a.addEdge(unresolvedEdge(owner))
			continue
		}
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

// hasSubjectID answers whether a subject of that id exists, in one lookup.
func (a *analyzer) hasSubjectID(id string) bool {
	return a.subjectIDs[id]
}
