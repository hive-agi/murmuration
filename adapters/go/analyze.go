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
	FormatVersion int       `json:"format_version"`
	Lang          string    `json:"lang"`
	Subjects      []Subject `json:"subjects"`
	Tests         []string  `json:"tests"`
	Edges         []Edge    `json:"edges"`
	Unresolved    []string  `json:"unresolved"`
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
}

type analyzer struct {
	root            string
	modPath         string
	fset            *token.FileSet
	pkgs            map[string]*packages.Package
	texts           map[string]string
	subjects        []Subject
	edges           []Edge
	tests           []string
	unresolved      map[string]bool
	covered         map[string][]span
	owners          map[string][]span
	fileMod         map[string]string
	illTyped        map[string]bool
	unresolvedEdges []string
}

func (a *analyzer) addSubject(s Subject, rel string, from, to int) {
	a.subjects = append(a.subjects, s)
	sp := span{from: from, to: to, id: s.ID}
	a.covered[rel] = append(a.covered[rel], sp)
	a.owners[rel] = append(a.owners[rel], sp)
}

func (a *analyzer) addEdge(e Edge) { a.edges = append(a.edges, e) }

func (a *analyzer) addUnresolved(id string) { a.unresolvedEdges = append(a.unresolvedEdges, id) }

func (a *analyzer) ownerAt(rel string, off int) string {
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
		return best.id
	}
	return a.fileMod[rel]
}

func (a *analyzer) rel(abs string) string {
	r, err := filepath.Rel(a.root, abs)
	if err != nil {
		return filepath.ToSlash(abs)
	}
	return filepath.ToSlash(r)
}

func (a *analyzer) text(rel string) string {
	if t, ok := a.texts[rel]; ok {
		return t
	}
	b, err := os.ReadFile(filepath.Join(a.root, filepath.FromSlash(rel)))
	if err != nil {
		return ""
	}
	a.texts[rel] = string(b)
	return a.texts[rel]
}

func (a *analyzer) offset(p token.Pos) int { return a.fset.Position(p).Offset }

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
func analyze(dir string, tags []string) (*Graph, error) {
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
		root:       root,
		modPath:    mod,
		fset:       fset,
		pkgs:       map[string]*packages.Package{},
		texts:      map[string]string{},
		unresolved: map[string]bool{},
		covered:    map[string][]span{},
		owners:     map[string][]span{},
		fileMod:    map[string]string{},
		illTyped:   map[string]bool{},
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
		a.processPackage(path, a.pkgs[path])
	}
	a.usesEdges(paths)
	return a.graph(), nil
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

func (a *analyzer) qualifier(self string) types.Qualifier {
	return func(p *types.Package) string {
		if p == nil || p.Path() == self {
			return ""
		}
		return p.Path()
	}
}

func (a *analyzer) typeStr(self string, t types.Type) string {
	return types.TypeString(t, a.qualifier(self))
}

// sigText is the interface text of a function, a method or a test function:
// its signature, with no body.
func (a *analyzer) sigText(self string, sig *types.Signature) string {
	return types.TypeString(sig, a.qualifier(self))
}

// underlyingText is the structure of a type: fields of a struct, methods of an
// interface, the text of any other type.
func (a *analyzer) underlyingText(self string, t types.Type) string {
	switch u := t.(type) {
	case *types.Struct:
		parts := make([]string, 0, u.NumFields())
		for i := 0; i < u.NumFields(); i++ {
			f := u.Field(i)
			ft := a.typeStr(self, f.Type())
			if f.Embedded() {
				parts = append(parts, ft)
			} else {
				parts = append(parts, f.Name()+" "+ft)
			}
			if tag := u.Tag(i); tag != "" {
				parts[len(parts)-1] += " " + strconv.Quote(tag)
			}
		}
		return "struct{" + strings.Join(parts, "; ") + "}"
	case *types.Interface:
		parts := make([]string, 0, u.NumExplicitMethods()+u.NumEmbeddeds())
		for i := 0; i < u.NumExplicitMethods(); i++ {
			m := u.ExplicitMethod(i)
			parts = append(parts, m.Name()+strings.TrimPrefix(a.typeStr(self, m.Type()), "func"))
		}
		for i := 0; i < u.NumEmbeddeds(); i++ {
			parts = append(parts, a.typeStr(self, u.EmbeddedType(i)))
		}
		return "interface{" + strings.Join(parts, "; ") + "}"
	default:
		return a.typeStr(self, t)
	}
}

// typeInterface is the interface text of a type: its definition with fields
// and its method set.
func (a *analyzer) typeInterface(self string, obj *types.TypeName) string {
	t := types.Unalias(obj.Type())
	var b strings.Builder
	b.WriteString("type ")
	b.WriteString(obj.Name())
	b.WriteString(" ")
	b.WriteString(a.underlyingText(self, t.Underlying()))
	if named, ok := t.(*types.Named); ok {
		methods := make([]string, 0, named.NumMethods())
		for i := 0; i < named.NumMethods(); i++ {
			m := named.Method(i)
			methods = append(methods, m.Name()+strings.TrimPrefix(a.typeStr(self, m.Type()), "func"))
		}
		sort.Strings(methods)
		if len(methods) > 0 {
			b.WriteString("\nmethod ")
			b.WriteString(strings.Join(methods, "\nmethod "))
		}
	}
	return b.String()
}

func namedTypeName(t types.Type) string {
	switch x := t.(type) {
	case *types.Pointer:
		return namedTypeName(x.Elem())
	case *types.Named:
		return x.Obj().Name()
	case *types.Alias:
		return namedTypeName(types.Unalias(x))
	}
	return ""
}

// valueInterface is the interface text of a variable or a constant: its type
// and, for a variable, its initializer; for a constant, its value.
func (a *analyzer) valueInterface(self string, obj types.Object, vs *ast.ValueSpec, rel, text string) string {
	switch o := obj.(type) {
	case *types.Const:
		return "const " + o.Name() + " " + a.typeStr(self, o.Type()) + " = " + o.Val().ExactString()
	case *types.Var:
		init := ""
		if len(vs.Values) > 0 {
			from := a.offset(vs.Values[0].Pos())
			to := a.offset(vs.Values[len(vs.Values)-1].End())
			if from >= 0 && to <= len(text) && from <= to {
				init = " = " + text[from:to]
			}
		}
		return "var " + o.Name() + " " + a.typeStr(self, o.Type()) + init
	}
	return obj.Name()
}

func (a *analyzer) bodyText(rel, text string, node ast.Node) string {
	if node == nil {
		return ""
	}
	from, to := a.offset(node.Pos()), a.offset(node.End())
	if from < 0 || to > len(text) || from > to {
		return ""
	}
	return text[from:to]
}

func (a *analyzer) processPackage(pkgPath string, p *packages.Package) {
	modID := "go:" + pkgPath
	if len(p.Errors) > 0 || p.IllTyped || len(p.TypeErrors) > 0 {
		a.illTyped[pkgPath] = true
	}
	files := make([]string, 0, len(p.Syntax))
	for _, f := range p.Syntax {
		rel := a.rel(a.fset.Position(f.Pos()).Filename)
		text := a.text(rel)
		files = append(files, rel)
		a.fileMod[rel] = modID
		isTestFile := strings.HasSuffix(rel, "_test.go")
		for _, d := range f.Decls {
			switch decl := d.(type) {
			case *ast.FuncDecl:
				a.funcDecl(p, pkgPath, rel, text, isTestFile, decl)
			case *ast.GenDecl:
				a.genDecl(p, pkgPath, rel, text, decl)
			}
		}
	}
	// the module: the text of its files outside every subject
	parts := make([]string, 0, len(files))
	for _, rel := range files {
		parts = append(parts, outside(a.text(rel), a.covered[rel]))
	}
	a.subjects = append(a.subjects, Subject{
		ID: modID, Kind: "module", Lang: lang, Module: pkgPath, Name: p.Name,
		File: first(files), Interface: "package " + p.Name, Body: strings.Join(parts, "\n"),
	})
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

func first(xs []string) string {
	if len(xs) == 0 {
		return ""
	}
	return xs[0]
}

func outside(text string, spans []span) string {
	if len(spans) == 0 {
		return text
	}
	sorted := append([]span(nil), spans...)
	sort.Slice(sorted, func(i, j int) bool {
		if sorted[i].from != sorted[j].from {
			return sorted[i].from < sorted[j].from
		}
		return sorted[i].to < sorted[j].to
	})
	var b strings.Builder
	pos := 0
	for _, s := range sorted {
		if s.from < pos {
			if s.to > pos {
				pos = s.to
			}
			continue
		}
		if s.from > len(text) {
			break
		}
		b.WriteString(text[pos:s.from])
		if s.to > len(text) {
			pos = len(text)
		} else {
			pos = s.to
		}
	}
	if pos < len(text) {
		b.WriteString(text[pos:])
	}
	return b.String()
}

func (a *analyzer) funcDecl(p *packages.Package, pkgPath, rel, text string, isTestFile bool, decl *ast.FuncDecl) {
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
	body := a.bodyText(rel, text, decl.Body)
	if isTestFile && decl.Recv == nil && isTestFuncName(name) && isTestSignature(name, sig) {
		id := "test:go:" + pkgPath + "." + name
		a.addSubject(Subject{
			ID: id, Kind: "test", Lang: lang, Module: pkgPath, Name: name, File: rel,
			Interface: a.sigText(pkgPath, sig), Body: body,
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
		ID: id, Kind: "definition", Lang: lang, Module: pkgPath, Name: subjectName, File: rel,
		Interface: a.sigText(pkgPath, sig), Body: body,
	}, rel, from, to)
	a.addEdge(edge(id, "go:"+pkgPath, "requires"))
}

func (a *analyzer) genDecl(p *packages.Package, pkgPath, rel, text string, decl *ast.GenDecl) {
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
				ID: id, Kind: kind, Lang: lang, Module: pkgPath, Name: ts.Name.Name,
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
						ID: mid, Kind: "definition", Lang: lang, Module: pkgPath,
						Name: ts.Name.Name + "." + m.Name(), File: rel,
						Interface: a.sigText(pkgPath, msig), Body: "",
					}, rel, from, to)
					a.addEdge(edge(mid, "go:"+pkgPath, "requires"))
				}
			}
		}
	case token.VAR, token.CONST:
		for _, spec := range decl.Specs {
			vs, ok := spec.(*ast.ValueSpec)
			if !ok {
				continue
			}
			from, to := a.offset(vs.Pos()), a.offset(vs.End())
			for _, nm := range vs.Names {
				if nm.Name == "_" {
					continue
				}
				obj := p.TypesInfo.Defs[nm]
				if obj == nil {
					continue
				}
				id := "go:" + pkgPath + "." + nm.Name
				a.addSubject(Subject{
					ID: id, Kind: "definition", Lang: lang, Module: pkgPath, Name: nm.Name,
					File: rel, Interface: a.valueInterface(pkgPath, obj, vs, rel, text), Body: "",
				}, rel, from, to)
				a.addEdge(edge(id, "go:"+pkgPath, "requires"))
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
			owner := a.ownerAt(rel, pos.Offset)
			if owner == "" {
				continue
			}
			target, ok := a.objectID(obj)
			if !ok || target == owner {
				continue
			}
			a.addEdge(edge(owner, target, "uses"))
		}
	}
}

func (a *analyzer) graph() *Graph {
	for pkgPath := range a.illTyped {
		a.addUnresolved("go:" + pkgPath)
	}
	for _, id := range a.unresolvedEdges {
		a.addEdge(unresolvedEdge(id))
	}
	// a package's own subjects share the package's uncertainty
	subjectModule := map[string]string{}
	for _, s := range a.subjects {
		subjectModule[s.ID] = s.Module
	}
	for _, id := range a.unresolvedEdges {
		for _, s := range a.subjects {
			if s.Module == id[len("go:"):] && s.ID != id {
				a.edges = append(a.edges, unresolvedEdge(s.ID))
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
	unresolved := make([]string, 0, len(a.unresolved))
	for u := range a.unresolved {
		unresolved = append(unresolved, u)
	}
	sort.Strings(unresolved)
	return &Graph{
		FormatVersion: 1,
		Lang:          lang,
		Subjects:      subjects,
		Tests:         tests,
		Edges:         edges,
		Unresolved:    unresolved,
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
