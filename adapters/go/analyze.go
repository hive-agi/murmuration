// Package main is murmuration's Go analyser.
//
// It loads a Go module under one build tag set with go/packages and prints
// one JSON object: the subjects and the edges of the module, in the neutral
// shape murmuration.edges describes. Hashes are computed on the Clojure side;
// a subject carries its interface text and its body text.
//
// Ids:
//
//	go:<import path>                          a package
//	go:<import path>.<Name>                   a function, type, variable, constant
//	go:<import path>.<Type>.<Method>          a method, or an interface method
//	test:go:<import path>.<TestName>          a test function (Test, Fuzz, Example)
//	file:<path relative to root>              a file a subject reads
//
// A test in an external _test package keeps its own package id: a test of
// package report_test is "test:go:<module>/report_test.TestName".
package main

import (
	"go/ast"
	"go/doc"
	"go/token"
	"go/types"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"golang.org/x/tools/go/packages"
)

const lang = "go"

// Graph is a murmuration graph: the keys of murmuration.edges/Graph.
type Graph struct {
	FormatVersion int                 `json:"format_version"`
	Lang          string              `json:"lang"`
	Subjects      []Subject           `json:"subjects"`
	Tests         []string            `json:"tests"`
	Edges         []Edge              `json:"edges"`
	Unresolved    []string            `json:"unresolved"`
	Bounds        map[string][]string `json:"bounds"`
	// Uncertain says for each subject with an edge to "*" why it has one.
	Uncertain map[string][]string `json:"uncertain,omitempty"`
}

// Subject is one unit a change can move. Interface and Body are texts the
// Clojure side hashes.
type Subject struct {
	ID        string `json:"id"`
	Kind      string `json:"kind"`
	Lang      string `json:"lang"`
	Module    string `json:"module,omitempty"`
	Name      string `json:"name,omitempty"`
	File      string `json:"file,omitempty"`
	Interface string `json:"interface"`
	Body      string `json:"body"`
	// CompiledOnly marks an example without an Output comment: go test
	// compiles it and never runs it.
	CompiledOnly bool `json:"compiled_only,omitempty"`
}

// Edge is from -> to: a move of To can move From.
type Edge struct {
	From       string `json:"from"`
	To         string `json:"to"`
	Kind       string `json:"kind"`
	On         string `json:"on"`
	Source     string `json:"source"`
	Confidence string `json:"confidence,omitempty"`
}

func edge(from, to, kind string) Edge {
	return Edge{From: from, To: to, Kind: kind, On: "body", Source: "analysis", Confidence: "seen"}
}

func unresolvedEdge(v string) Edge {
	return Edge{From: v, To: "*", Kind: "names-at-run-time", On: "body",
		Source: "analysis", Confidence: "unresolved"}
}

type span struct {
	from, to int
	id       string
	ids      []string // several owners of one span (a multi-name ValueSpec)
}

type analyzer struct {
	root         string
	modPath      string
	fset         *token.FileSet
	pkgs         map[string]*packages.Package
	texts        map[string]string
	subjects     []Subject
	edges        []Edge
	tests        []string
	reasons      map[string]map[string]bool // why a subject is an uncertain lookup
	covered      map[string][]span
	owners       map[string][]span
	fileMod      map[string]string
	illTyped     map[string]bool // packages that are uncertain as a whole
	pkgMembers   map[string][]string
	fileSubjects map[string]bool
	dirFailed    map[string]bool // directories whose walk or file read failed (T1)
	subjectIDs   map[string]bool
	bounds       map[string][]string
	textErr      error
}

func (a *analyzer) addSubject(s Subject, rel string, from, to int) {
	a.subjects = append(a.subjects, s)
	a.subjectIDs[s.ID] = true
	sp := span{from: from, to: to, id: s.ID}
	a.covered[rel] = append(a.covered[rel], sp)
	a.owners[rel] = append(a.owners[rel], sp)
}

func (a *analyzer) addEdge(e Edge) { a.edges = append(a.edges, e) }

// uncertain marks a subject as an uncertain lookup: it depends on "*", and why,
// with the place in the source when there is one.
func (a *analyzer) uncertain(id string, at token.Pos, why string) {
	a.addEdge(unresolvedEdge(id))
	if at.IsValid() {
		pos := a.fset.Position(at)
		why += ", " + a.rel(pos.Filename) + ":" + strconv.Itoa(pos.Line)
	}
	if a.reasons[id] == nil {
		a.reasons[id] = map[string]bool{}
	}
	a.reasons[id][why] = true
}

// ownersAt answers every subject whose span covers off: a whole ValueSpec of
// several names belongs to each of its non-blank names (S10), so an offset in
// it may have several owners.
func (a *analyzer) ownersAt(rel string, off int) []string {
	var best *span
	for i := range a.owners[rel] {
		sp := &a.owners[rel][i]
		if sp.from <= off && off < sp.to {
			if best == nil || sp.to-sp.from < best.to-best.from {
				best = sp
			}
		}
	}
	if best != nil {
		if len(best.ids) > 0 {
			return best.ids
		}
		return []string{best.id}
	}
	if id := a.fileMod[rel]; id != "" {
		return []string{id}
	}
	return nil
}

func modulePath(root string) (string, error) {
	b, err := os.ReadFile(filepath.Join(root, "go.mod"))
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(strings.TrimSpace(line))
		if len(f) >= 2 && f[0] == "module" {
			return strings.Trim(f[1], `"`), nil
		}
	}
	return "", nil
}

// analyze reads the module in dir under the build tags and returns its graph.
// A package whose tests would be missing from it is an error.
func analyze(dir string, tags []string) (*Graph, error) {
	return analyzeRevision(dir, tags, false)
}

// analyzeRevision is analyze; `tolerant` goes on when a package does not load,
// for an old revision, where the files git ignores are not there.
func analyzeRevision(dir string, tags []string, tolerant bool) (*Graph, error) {
	root, err := filepath.Abs(dir)
	if err != nil {
		return nil, err
	}
	mod, err := modulePath(root)
	if err != nil {
		return nil, err
	}
	fset := token.NewFileSet()
	cfg := &packages.Config{
		Mode: packages.NeedName | packages.NeedFiles | packages.NeedCompiledGoFiles |
			packages.NeedImports | packages.NeedModule | packages.NeedTypes |
			packages.NeedTypesInfo | packages.NeedSyntax | packages.NeedForTest,
		Dir:   root,
		Tests: true,
		Fset:  fset,
	}
	if len(tags) > 0 {
		cfg.BuildFlags = []string{"-tags=" + strings.Join(tags, ",")}
	}
	loaded, err := packages.Load(cfg, "./...")
	if err != nil {
		return nil, err
	}
	a := &analyzer{
		root:         root,
		modPath:      mod,
		fset:         fset,
		pkgs:         map[string]*packages.Package{},
		texts:        map[string]string{},
		reasons:      map[string]map[string]bool{},
		covered:      map[string][]span{},
		owners:       map[string][]span{},
		fileMod:      map[string]string{},
		illTyped:     map[string]bool{},
		pkgMembers:   map[string][]string{},
		fileSubjects: map[string]bool{},
		dirFailed:    map[string]bool{},
		subjectIDs:   map[string]bool{},
	}
	for _, p := range loaded {
		// the generated test main binary is not a subject of the module
		if p.Name == "main" && strings.HasSuffix(p.PkgPath, ".test") {
			continue
		}
		if !within(root, p.Dir) {
			continue
		}
		// a package may be loaded twice (plain and with its tests); keep the
		// one that holds the most files, so definitions are seen once.
		if old, ok := a.pkgs[p.PkgPath]; ok && len(old.Syntax) >= len(p.Syntax) {
			continue
		}
		a.pkgs[p.PkgPath] = p
	}
	paths := make([]string, 0, len(a.pkgs))
	for path := range a.pkgs {
		paths = append(paths, path)
	}
	sort.Strings(paths)
	for _, path := range paths {
		a.pkgs[path].Syntax = dropUnplaced(a.pkgs[path].Syntax)
		a.processPackage(path, a.pkgs[path])
	}
	if err := a.loadError(loaded); err != nil && !tolerant {
		return nil, err
	}
	// bounds first: the binary membership it records is read by chdirBinaries
	a.addBounds(loaded)
	a.implementsEdges()
	a.externalInterfaceEdges()
	a.packageEdges()
	a.typeShapeEdges()
	a.testMainEdges()
	a.testBinaryEdges()
	v := newValues(a, paths)
	a.fileReadEdges(paths, v)
	a.fuzzCorpusEdges(paths)
	a.stringPathEdges(paths, v)
	a.uncertainReaderEdges(paths)
	a.embedEdges(paths)
	a.uncertainEdges(paths)
	a.triggerEdges()
	a.usesEdges(paths)
	// an unreadable .go file ends the run with an error (S8): never go on with
	// an empty text
	if a.textErr != nil {
		return nil, a.textErr
	}
	return a.graph(), nil
}

// sortedPaths answers the package paths of the map, sorted.
func sortedPaths(pkgs map[string]*packages.Package) []string {
	paths := make([]string, 0, len(pkgs))
	for path := range pkgs {
		paths = append(paths, path)
	}
	sort.Strings(paths)
	return paths
}

func within(root, dir string) bool {
	if dir == "" {
		return false
	}
	r, err := filepath.Rel(root, dir)
	if err != nil {
		return false
	}
	return r == "." || (!strings.HasPrefix(r, "..") && !filepath.IsAbs(r))
}

func (a *analyzer) processPackage(pkgPath string, p *packages.Package) {
	modID := "go:" + pkgPath
	if len(p.Errors) > 0 || p.IllTyped || len(p.TypeErrors) > 0 {
		a.uncertainPackage(pkgPath, "the package does not type-check")
	}
	files := make([]string, 0, len(p.Syntax))
	stripped := map[string]string{}
	hasNonTestFile := false
	for _, f := range p.Syntax {
		rel := a.rel(a.fset.Position(f.Pos()).Filename)
		text := a.text(rel)
		files = append(files, rel)
		stripped[rel] = stripComments(text, a.commentKeepSet(f))
		isTestFile := strings.HasSuffix(rel, "_test.go")
		if !isTestFile {
			hasNonTestFile = true
		}
		// a subject declared in a _test.go file is compiled only into the
		// test binary of its own directory, never into another package's
		// binary: its module is "<pkg>.test" (R21)
		module := pkgPath
		if isTestFile {
			module = testBinary(pkgPath) + ".test"
		}
		a.fileMod[rel] = modID
		// what go test itself asks: it runs an example with an output only
		compiledOnly := map[string]bool{}
		if isTestFile {
			for _, ex := range doc.Examples(f) {
				compiledOnly["Example"+ex.Name] = ex.Output == "" && !ex.EmptyOutput
			}
		}
		for _, d := range f.Decls {
			switch decl := d.(type) {
			case *ast.FuncDecl:
				a.funcDecl(p, pkgPath, module, rel, text, isTestFile, compiledOnly[decl.Name.Name], decl)
			case *ast.GenDecl:
				a.genDecl(p, pkgPath, module, rel, text, decl)
			}
		}
	}
	// the module: the text of its files outside every subject, comments
	// blanked out, so neither a comment nor whitespace moves the package
	parts := make([]string, 0, len(files))
	for _, rel := range files {
		parts = append(parts, outside(stripped[rel], a.covered[rel]))
	}
	// the external test package P_test is compiled only into P's test binary
	pkgModule := pkgPath
	if !hasNonTestFile {
		pkgModule = testBinary(pkgPath) + ".test"
	}
	a.subjects = append(a.subjects, Subject{
		ID: modID, Kind: "module", Lang: lang, Module: pkgModule, Name: p.Name,
		File: first(files), Interface: "package " + p.Name, Body: strings.Join(parts, "\n"),
	})
	a.subjectIDs[modID] = true
	// module -> module :requires for every import that is a package of this module
	seen := map[string]bool{}
	for _, f := range p.Syntax {
		for _, imp := range f.Imports {
			path, err := strconv.Unquote(imp.Path.Value)
			if err != nil || path == pkgPath || !a.isProject(path) || seen[path] {
				continue
			}
			seen[path] = true
			a.addEdge(edge(modID, "go:"+path, "requires"))
		}
	}
}

func (a *analyzer) isProject(path string) bool {
	_, ok := a.pkgs[path]
	return ok
}

func (a *analyzer) funcDecl(p *packages.Package, pkgPath, module, rel, text string, isTestFile, compiledOnly bool, decl *ast.FuncDecl) {
	name := decl.Name.Name
	obj, _ := p.TypesInfo.Defs[decl.Name].(*types.Func)
	if obj == nil {
		return
	}
	sig, ok := obj.Type().(*types.Signature)
	if !ok {
		return
	}
	// init() belongs to the package: its body stays in the module text
	if decl.Recv == nil && name == "init" {
		return
	}
	from, to := a.offset(decl.Pos()), a.offset(decl.End())
	body := ""
	if decl.Body != nil { // none in a declaration of an assembly function
		body = a.bodyText(rel, text, decl.Body)
	}
	if isTestFile && decl.Recv == nil && isTestFuncName(name) && isTestSignature(name, sig) {
		id := "test:go:" + pkgPath + "." + name
		a.addSubject(Subject{
			ID: id, Kind: "test", Lang: lang, Module: module, Name: name, File: rel,
			Interface: a.sigText(pkgPath, sig), Body: body, CompiledOnly: compiledOnly,
		}, rel, from, to)
		a.tests = append(a.tests, id)
		a.addEdge(edge(id, "go:"+pkgPath, "uses"))
		return
	}
	recv := ""
	if decl.Recv != nil && sig.Recv() != nil {
		recv = namedTypeName(sig.Recv().Type())
	}
	id := "go:" + pkgPath + "." + name
	subjectName := name
	if recv != "" {
		id = "go:" + pkgPath + "." + recv + "." + name
		subjectName = recv + "." + name
	}
	a.addSubject(Subject{
		ID: id, Kind: "definition", Lang: lang, Module: module, Name: subjectName, File: rel,
		Interface: a.sigText(pkgPath, sig), Body: body,
	}, rel, from, to)
	a.addEdge(edge(id, "go:"+pkgPath, "requires"))
}

func (a *analyzer) genDecl(p *packages.Package, pkgPath, module, rel, text string, decl *ast.GenDecl) {
	switch decl.Tok {
	case token.TYPE:
		for _, spec := range decl.Specs {
			ts, ok := spec.(*ast.TypeSpec)
			if !ok || ts.Name.Name == "_" {
				continue
			}
			obj, _ := p.TypesInfo.Defs[ts.Name].(*types.TypeName)
			if obj == nil {
				continue
			}
			from, to := a.offset(ts.Pos()), a.offset(ts.End())
			id := "go:" + pkgPath + "." + ts.Name.Name
			kind := "definition"
			it, isIface := obj.Type().Underlying().(*types.Interface)
			if isIface {
				kind = "dispatch"
			}
			a.addSubject(Subject{
				ID: id, Kind: kind, Lang: lang, Module: module, Name: ts.Name.Name,
				File: rel, Interface: a.typeInterface(pkgPath, obj), Body: "",
			}, rel, from, to)
			a.addEdge(edge(id, "go:"+pkgPath, "requires"))
			if isIface {
				for i := 0; i < it.NumExplicitMethods(); i++ {
					m := it.ExplicitMethod(i)
					msig, ok := m.Type().(*types.Signature)
					if !ok {
						continue
					}
					mid := "go:" + pkgPath + "." + ts.Name.Name + "." + m.Name()
					a.addSubject(Subject{
						ID: mid, Kind: "definition", Lang: lang, Module: module,
						Name: ts.Name.Name + "." + m.Name(), File: rel,
						Interface: a.sigText(pkgPath, msig), Body: "",
					}, rel, from, to)
					a.addEdge(edge(mid, "go:"+pkgPath, "requires"))
				}
			}
		}
	case token.VAR, token.CONST:
		var above []string // the names whose values a constant without one repeats
		for _, spec := range decl.Specs {
			vs, ok := spec.(*ast.ValueSpec)
			if !ok {
				continue
			}
			from, to := a.offset(vs.Pos()), a.offset(vs.End())
			var specIDs []string
			for _, nm := range vs.Names {
				if nm.Name == "_" {
					continue
				}
				obj := p.TypesInfo.Defs[nm]
				if obj == nil {
					continue
				}
				id := "go:" + pkgPath + "." + nm.Name
				specIDs = append(specIDs, id)
				a.addSubject(Subject{
					ID: id, Kind: "definition", Lang: lang, Module: module, Name: nm.Name,
					File: rel, Interface: a.valueInterface(pkgPath, obj, vs, rel, text), Body: "",
				}, rel, from, to)
				a.addEdge(edge(id, "go:"+pkgPath, "requires"))
				if decl.Tok == token.CONST && len(vs.Values) == 0 && isString(obj.Type()) {
					for _, from := range above {
						a.addEdge(edge(id, from, "uses"))
					}
				}
				// a package depends on a member of its own only when declaring
				// it runs code: a constant never, and a variable only when its
				// initializer is not pure
				if decl.Tok == token.VAR && !a.pureInit(p, vs, nm) {
					a.pkgMembers[pkgPath] = append(a.pkgMembers[pkgPath], id)
				}
			}
			if len(vs.Values) > 0 {
				above = specIDs
			}
			// the span of the whole spec belongs to every non-blank name of it
			// (S10): every use in the spec moves every name, whatever its
			// position. Constants need no change: their text holds the value.
			if decl.Tok == token.VAR && len(specIDs) > 1 {
				for i := len(specIDs); i > 0; i-- {
					sp := &a.owners[rel][len(a.owners[rel])-i]
					if sp.from == from && sp.to == to {
						sp.ids = specIDs
					}
				}
			}
		}
	}
}

// objectID is the subject id of an object a name resolves to, when that object
// belongs to a package of this module.
func (a *analyzer) objectID(obj types.Object) (string, bool) {
	pkg := obj.Pkg()
	if pkg == nil || !a.isProject(pkg.Path()) {
		return "", false
	}
	switch o := obj.(type) {
	case *types.Func:
		sig, ok := o.Type().(*types.Signature)
		if !ok {
			return "", false
		}
		if sig.Recv() != nil {
			t := namedTypeName(sig.Recv().Type())
			if t == "" {
				return "", false
			}
			return "go:" + pkg.Path() + "." + t + "." + o.Name(), true
		}
		return "go:" + pkg.Path() + "." + o.Name(), true
	case *types.TypeName:
		return "go:" + pkg.Path() + "." + o.Name(), true
	case *types.Var, *types.Const:
		if o.Parent() != pkg.Scope() {
			return "", false
		}
		return "go:" + pkg.Path() + "." + o.Name(), true
	}
	return "", false
}

// usesEdges records every name that resolves to a subject of this module as
// an edge from the innermost subject around the name, or from the package.
func (a *analyzer) usesEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		for ident, obj := range p.TypesInfo.Uses {
			pos := a.fset.Position(ident.Pos())
			rel := a.rel(pos.Filename)
			target, ok := a.objectID(obj)
			if !ok {
				continue
			}
			for _, owner := range a.ownersAt(rel, pos.Offset) {
				if target == owner {
					continue
				}
				a.addEdge(edge(owner, target, "uses"))
			}
		}
	}
}

func (a *analyzer) graph() *Graph {
	// a package that did not type-check is uncertain as a whole: the package
	// and every subject of it are uncertain lookups, so every test of it and
	// every test whose binary links it always runs. The rest of the module is
	// not marked: :unresolved stays empty.
	for pkgPath := range a.illTyped {
		binary := testBinary(pkgPath) + ".test"
		for why := range a.reasons["go:"+pkgPath] {
			for _, s := range a.subjects {
				if s.Module == pkgPath || s.Module == binary {
					a.uncertain(s.ID, token.NoPos, why)
				}
			}
		}
	}
	subjects := append([]Subject(nil), a.subjects...)
	sort.Slice(subjects, func(i, j int) bool { return subjects[i].ID < subjects[j].ID })
	seen := map[Edge]bool{}
	edges := make([]Edge, 0, len(a.edges))
	for _, e := range a.edges {
		if seen[e] {
			continue
		}
		seen[e] = true
		edges = append(edges, e)
	}
	sort.Slice(edges, func(i, j int) bool {
		if edges[i].From != edges[j].From {
			return edges[i].From < edges[j].From
		}
		if edges[i].To != edges[j].To {
			return edges[i].To < edges[j].To
		}
		return edges[i].Kind < edges[j].Kind
	})
	tests := append([]string(nil), a.tests...)
	sort.Strings(tests)
	// :unresolved stays empty: an unanalysed part of the module is an
	// uncertain lookup of its subjects, never the whole domain
	bounds := a.bounds
	if bounds == nil {
		bounds = map[string][]string{}
	}
	uncertain := make(map[string][]string, len(a.reasons))
	for id, whys := range a.reasons {
		for why := range whys {
			uncertain[id] = append(uncertain[id], why)
		}
		sort.Strings(uncertain[id])
	}
	return &Graph{
		FormatVersion: 1,
		Lang:          lang,
		Subjects:      subjects,
		Tests:         tests,
		Edges:         edges,
		Unresolved:    []string{},
		Bounds:        bounds,
		Uncertain:     uncertain,
	}
}

func isTestFuncName(name string) bool {
	for _, prefix := range []string{"Test", "Fuzz", "Example"} {
		if !strings.HasPrefix(name, prefix) {
			continue
		}
		if len(name) == len(prefix) {
			return true
		}
		if c := name[len(prefix)]; !(c >= 'a' && c <= 'z') {
			return true
		}
	}
	return false
}

func isTestSignature(name string, sig *types.Signature) bool {
	if sig.Variadic() || sig.Results().Len() != 0 {
		return false
	}
	switch {
	case strings.HasPrefix(name, "Test"):
		return sig.Params().Len() == 1 && isPointerTo(sig.Params().At(0).Type(), "testing", "T")
	case strings.HasPrefix(name, "Fuzz"):
		return sig.Params().Len() == 1 && isPointerTo(sig.Params().At(0).Type(), "testing", "F")
	case strings.HasPrefix(name, "Example"):
		return sig.Params().Len() == 0
	}
	return false
}

func isPointerTo(t types.Type, path, name string) bool {
	ptr, ok := t.(*types.Pointer)
	if !ok {
		return false
	}
	named, ok := types.Unalias(ptr.Elem()).(*types.Named)
	if !ok || named.Obj().Pkg() == nil {
		return false
	}
	return named.Obj().Pkg().Path() == path && named.Obj().Name() == name
}
