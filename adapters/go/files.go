package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"go/ast"
	"go/token"
	"go/types"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"golang.org/x/tools/go/packages"
)

// errSymlink stops a directory walk at a symbolic link: a path through a link
// is an uncertain lookup of the owner (S6).
var errSymlink = errors.New("symbolic link in directory walk")

// fileReaders are the functions that read what one of their arguments names: a
// file, a directory with all it holds, or the files a pattern matches.
var fileReaders = map[string]reader{
	"os.ReadFile":           {kind: textReader},
	"os.Open":               {},
	"os.OpenFile":           {},
	"os.Create":             {},
	"os.Stat":               {},
	"os.Lstat":              {},
	"os.Rename":             {also: 1},
	"os.Truncate":           {},
	"os.Chmod":              {},
	"os.Chtimes":            {},
	"os.Chown":              {},
	"os.Lchown":             {},
	"os.Remove":             {},
	"os.RemoveAll":          {},
	"os.Chdir":              {},
	"os.DirFS":              {},
	"os.ReadDir":            {},
	"io/ioutil.ReadFile":    {kind: textReader},
	"io/ioutil.ReadDir":     {},
	"path/filepath.Walk":    {},
	"path/filepath.WalkDir": {},
	"path/filepath.Glob":    {kind: patternReader},
	"go/parser.ParseFile":   {kind: sourceReader, arg: 1},
	"go/parser.ParseDir":    {arg: 1},
}

type reader struct {
	kind readerKind
	arg  int // the argument that is the path
	also int // another one, when not 0
}

func (r reader) reads(index int) bool {
	return index == r.arg || r.also != 0 && index == r.also
}

// hasSource answers whether a call gives the text of the file with its name, so
// that nothing is read.
func hasSource(p *packages.Package, call *ast.CallExpr, r reader) bool {
	if r.kind != sourceReader || len(call.Args) <= r.arg+1 {
		return false
	}
	t := p.TypesInfo.TypeOf(call.Args[r.arg+1])
	return t != nil && isText(t)
}

type readerKind int

const (
	pathReader    readerKind = iota // a file or a directory
	textReader                      // a file; for a directory it only fails
	sourceReader                    // a file, unless the next argument is its text
	patternReader                   // what a pattern matches
)

// fileReadEdges follows every reader function by use, not only by call: a
// reader used as a value, as an argument, through a dot import or in any
// other form names files the source does not bound, so its owner is an
// uncertain lookup. A direct call reads the paths its argument can be, see
// followRead.
func (a *analyzer) fileReadEdges(paths []string, v *values) {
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
			name := fn.Pkg().Path() + "." + fn.Name()
			r, known := fileReaders[name]
			if !known || isMethodOfFile(fn) {
				continue
			}
			pos := a.fset.Position(ident.Pos())
			rel := a.rel(pos.Filename)
			owners := a.ownersAt(rel, pos.Offset)
			if len(owners) == 0 {
				continue
			}
			call, isCall := direct[ident]
			if !isCall || len(call.Args) <= r.arg {
				a.uncertainAt(ident.Pos(), name+" used as a value")
				continue
			}
			if hasSource(p, call, r) {
				continue
			}
			at := v.places[a.fset.File(ident.Pos())]
			v.steps = mostSteps
			for i, arg := range call.Args {
				if r.reads(i) {
					a.followRead(v, chdir, reading{name, r.kind, at, arg}, bindings{}, at, ident.Pos())
				}
			}
		}
	}
}

// isMethodOfFile: f.Truncate and f.Chmod take no path, the file is open already.
func isMethodOfFile(fn *types.Func) bool {
	sig, ok := fn.Type().(*types.Signature)
	if !ok || sig.Recv() == nil || namedTypeName(sig.Recv().Type()) != "File" {
		return false
	}
	switch fn.Name() {
	case "Truncate", "Chmod", "Chown":
		return true
	}
	return false
}

// isText: a string or a []byte.
func isText(t types.Type) bool {
	if s, ok := t.Underlying().(*types.Slice); ok {
		return isByteType(s.Elem())
	}
	return isString(t)
}

// uncertainAt makes whoever owns the source at `at` an uncertain lookup.
func (a *analyzer) uncertainAt(at token.Pos, why string) {
	pos := a.fset.Position(at)
	for _, owner := range a.ownersAt(a.rel(pos.Filename), pos.Offset) {
		a.uncertain(owner, at, why)
	}
}

// reading is one call of a reader: `path` is the argument that names the file.
type reading struct {
	name string
	kind readerKind
	at   *place
	path ast.Expr
}

// mostSteps is how far the paths of one reader are followed.
const mostSteps = 20000

// followRead gives the edges for what a reader reads. `bound` are the calls that
// lead to it so far; `outer` is where the first of them stands, at `mention`.
//   - A path that needs a parameter is followed into each call of the function,
//     and a function that is used in another way makes its user uncertain.
//   - A path that the source does not bound makes its owner uncertain: that is
//     where the unbounded part stands, on the way of whoever reads it.
//   - A path that is bound belongs to the outermost caller. It has to be in a
//     _test.go file: a relative path resolves in the directory of the test that
//     runs, which another file does not say. A test binary that changes its
//     directory does not say it either.
func (a *analyzer) followRead(v *values, chdir map[string]bool, r reading, bound bindings, outer *place, mention token.Pos) {
	found := v.of(r.at, r.path, nil, bound, nil)
	switch {
	case found.unbounded != token.NoPos:
		a.uncertainAt(found.unbounded, r.name+" of a computed path")
		return
	case found.needs != nil:
		for _, u := range v.idUses[found.needs.id] {
			if call := v.callOf(u); call != nil {
				a.followRead(v, chdir, r, bound.with(found.needs, call, u.at), u.at, u.id.Pos())
			} else {
				a.uncertainAt(u.id.Pos(), found.needs.decl.Name.Name+", which hands a path to "+r.name+", used as a value")
			}
		}
		return
	}
	pos := a.fset.Position(mention)
	owners := a.ownersAt(outer.rel, pos.Offset)
	for _, path := range found.texts {
		path = strings.TrimPrefix(path, runDir)
		if path == "" {
			continue // names nothing: the reader fails
		}
		why := ""
		switch {
		case !strings.HasSuffix(outer.rel, "_test.go"):
			why = " outside a test file"
		case chdir[testBinary(outer.path)]:
			why = " in a test binary that changes its directory"
		}
		for _, owner := range owners {
			if why != "" {
				a.uncertain(owner, mention, r.name+why)
			} else {
				a.pathEdge(owner, outer.p.Dir, path, mention, r)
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

// pathEdge records that owner reads the file or the directory at path, relative
// to dir (the package directory, which is the working directory of a test), or
// what the pattern `path` matches. A path outside the module, one that is not
// there, or one that goes through a symbolic link is unresolved (S6), and so is
// one that names .git (Q2) or the module as a whole.
func (a *analyzer) pathEdge(owner, dir, path string, at token.Pos, r reading) {
	named := r.name + " of " + strconv.Quote(path)
	abs := filepath.Clean(path)
	if r.kind == patternReader {
		abs = beforePattern(path)
	}
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(dir, abs)
	}
	if !within(a.root, abs) || a.goesThroughSymlink(abs) {
		a.uncertain(owner, at, named+", which is outside the module or behind a symbolic link")
		return
	}
	rel := a.rel(abs)
	info, err := os.Stat(abs)
	isDir := err == nil && info.IsDir()
	switch {
	case isDir && r.kind == textReader:
		return
	case isDir && abs == a.root:
		a.uncertain(owner, at, named+", which is the whole module")
		return
	case isDir:
		rel += "/"
	}
	if namesDotGit(rel) || (isDir && !a.addDirSubject(rel)) || (!isDir && !a.addFileSubject(rel)) {
		a.uncertain(owner, at, named+", which cannot be read")
		return
	}
	a.addEdge(Edge{From: owner, To: "file:" + rel, Kind: "reads-resource", On: "body",
		Source: "analysis", Confidence: "seen"})
}

// beforePattern is the directory that a pattern of filepath.Glob starts from:
// what stands before its first element with a special character.
func beforePattern(pattern string) string {
	dir := pattern
	for strings.ContainsAny(dir, `*?[\`) {
		parent := filepath.Dir(dir)
		if parent == dir {
			return "."
		}
		dir = parent
	}
	return dir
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
							a.embedPatternEdges(owner, p.Dir, pat, nm.Pos())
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

func (a *analyzer) embedPatternEdges(owner, dir, pattern string, at token.Pos) {
	unclear := func(why string) { a.uncertain(owner, at, "go:embed "+pattern+" "+why) }
	pat := strings.TrimPrefix(pattern, "all:")
	abs := pat
	if !filepath.IsAbs(abs) {
		abs = filepath.Join(dir, pat)
	}
	matches, err := filepath.Glob(abs)
	if err != nil || len(matches) == 0 {
		unclear("matches nothing")
		return
	}
	var files []string
	for _, m := range matches {
		if a.goesThroughSymlink(m) {
			unclear("goes through a symbolic link")
			continue
		}
		info, err := os.Stat(m)
		if err != nil {
			unclear("cannot be read")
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
			unclear("cannot be read")
			continue
		}
		files = append(files, sub...)
	}
	for _, f := range files {
		if !within(a.root, f) {
			unclear("leads out of the module")
			continue
		}
		rel := a.rel(f)
		if !a.addFileSubject(rel) {
			unclear("cannot be read")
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
