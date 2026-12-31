package main

import (
	"go/ast"
	"go/constant"
	"go/token"
	"go/types"
	"path/filepath"
	"sort"

	"golang.org/x/tools/go/packages"
)

// This file answers which texts an expression can be, as far as the source says
// so: constants, what is put together from them, the variables, parameters,
// results, lists and fields they go through. It does not follow the order of
// the statements: a variable is every value it is given anywhere. Whatever it
// does not know in full is unbounded, and never a part of the texts.

// place is one file of a package of the module.
type place struct {
	p    *packages.Package
	path string // the import path
	file *ast.File
	rel  string
}

// use is one mention of an object.
type use struct {
	at *place
	id *ast.Ident
}

// function is a function of the module, no method. Every way to run it is a
// mention of its name.
type function struct {
	id      string
	at      *place
	decl    *ast.FuncDecl
	params  []types.Object // nil where a parameter has no name
	returns []*ast.ReturnStmt
}

type parameter struct {
	fn    *function
	index int
}

// given is a value a variable is given: result `result` of the expression, or
// an element or a key of it (`step`) when the variable runs over it.
type given struct {
	expr   ast.Expr
	result int // -1: the expression is one value
	step   string
}

// variable is what the source does with a local variable.
type variable struct {
	at       *place
	declared bool // by := or var: every value it is given is in `values`
	changed  bool // in a way that `values` does not show
	values   []given
}

const (
	element = "[]" // of a list, or the value of a map entry
	mapKey  = "[key]"
)

// values is the index of the module that both questions need.
type values struct {
	a         *analyzer
	places    map[*token.File]*place
	parents   map[*place]map[ast.Node]ast.Node
	uses      map[types.Object][]use // local objects
	idUses    map[string][]use       // functions and constants of a package, by id
	variables map[types.Object]*variable
	params    map[types.Object]parameter
	functions map[string]*function
	results   map[types.Object]bool // named results, of closures and methods too
	steps     int                   // what is left to do before a question is given up

	otherTests   bool // see findOtherTests
	outputIsRead bool // see findOutput
}

func newValues(a *analyzer, paths []string) *values {
	v := &values{
		a:         a,
		places:    map[*token.File]*place{},
		parents:   map[*place]map[ast.Node]ast.Node{},
		uses:      map[types.Object][]use{},
		idUses:    map[string][]use{},
		variables: map[types.Object]*variable{},
		params:    map[types.Object]parameter{},
		functions: map[string]*function{},
		results:   map[types.Object]bool{},
	}
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		for _, f := range p.Syntax {
			at := &place{p: p, path: path, file: f, rel: a.rel(a.fset.Position(f.Pos()).Filename)}
			v.places[a.fset.File(f.Pos())] = at
			v.readFile(at)
			v.findOtherTests(at)
			v.findOutput(at)
		}
	}
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		for id, obj := range p.TypesInfo.Uses {
			at := v.places[a.fset.File(id.Pos())]
			if at == nil || obj.Pkg() == nil {
				continue
			}
			if key, ok := v.idOf(obj); ok {
				v.idUses[key] = append(v.idUses[key], use{at, id})
			} else if _, isVar := obj.(*types.Var); isVar {
				v.uses[obj] = append(v.uses[obj], use{at, id})
			} else if _, isConst := obj.(*types.Const); isConst {
				v.uses[obj] = append(v.uses[obj], use{at, id})
			}
		}
	}
	for _, list := range v.uses {
		sortUses(list)
	}
	for _, list := range v.idUses {
		sortUses(list)
	}
	return v
}

func sortUses(list []use) {
	sort.Slice(list, func(i, j int) bool { return list[i].id.Pos() < list[j].id.Pos() })
}

// idOf is the id of a function, no method, or of a constant that a package of
// the module declares outside its functions: the same object is another value in
// each package that is type-checked with it.
func (v *values) idOf(obj types.Object) (string, bool) {
	switch o := obj.(type) {
	case *types.Func:
		if sig, ok := o.Type().(*types.Signature); !ok || sig.Recv() != nil {
			return "", false
		}
	case *types.Const:
		if o.Parent() != o.Pkg().Scope() {
			return "", false
		}
	default:
		return "", false
	}
	return v.a.objectID(obj)
}

// readFile records what the file does with its variables, and its functions.
func (v *values) readFile(at *place) {
	info := at.p.TypesInfo
	for _, d := range at.file.Decls {
		decl, ok := d.(*ast.FuncDecl)
		if !ok || decl.Recv != nil || decl.Body == nil {
			continue
		}
		obj, ok := info.Defs[decl.Name].(*types.Func)
		if !ok || decl.Type.TypeParams != nil {
			continue
		}
		id, ok := v.a.objectID(obj)
		if !ok {
			continue
		}
		fn := &function{id: id, at: at, decl: decl}
		for _, field := range decl.Type.Params.List {
			_, variadic := field.Type.(*ast.Ellipsis)
			if len(field.Names) == 0 {
				fn.params = append(fn.params, nil)
			}
			for _, name := range field.Names {
				obj := info.Defs[name]
				if obj != nil && !variadic {
					v.params[obj] = parameter{fn, len(fn.params)}
				}
				fn.params = append(fn.params, obj)
			}
		}
		ast.Inspect(decl.Body, func(n ast.Node) bool {
			switch x := n.(type) {
			case *ast.FuncLit:
				return false
			case *ast.ReturnStmt:
				fn.returns = append(fn.returns, x)
			}
			return true
		})
		v.functions[id] = fn
	}
	ast.Inspect(at.file, func(n ast.Node) bool {
		switch x := n.(type) {
		case *ast.FuncType:
			if x.Results != nil {
				for _, field := range x.Results.List {
					for _, name := range field.Names {
						if obj := info.Defs[name]; obj != nil {
							v.results[obj] = true
						}
					}
				}
			}
		case *ast.AssignStmt:
			for i, left := range x.Lhs {
				value := given{result: -1}
				if len(x.Lhs) == len(x.Rhs) {
					value.expr = x.Rhs[i]
				} else {
					value.expr, value.result = x.Rhs[0], i
				}
				v.give(at, left, value, x.Tok)
			}
		case *ast.ValueSpec:
			for i, name := range x.Names {
				switch {
				case len(x.Values) == 0:
					v.give(at, name, given{}, token.DEFINE)
				case len(x.Values) == len(x.Names):
					v.give(at, name, given{expr: x.Values[i], result: -1}, token.DEFINE)
				default:
					v.give(at, name, given{expr: x.Values[0], result: i}, token.DEFINE)
				}
			}
		case *ast.RangeStmt:
			step := mapKey
			if t := info.TypeOf(x.X); t == nil || !isMap(t) {
				step = "" // an index
			}
			if x.Key != nil {
				if step == "" {
					v.change(at, x.Key)
				} else {
					v.give(at, x.Key, given{expr: x.X, result: -1, step: mapKey}, x.Tok)
				}
			}
			if x.Value != nil {
				v.give(at, x.Value, given{expr: x.X, result: -1, step: element}, x.Tok)
			}
		case *ast.IncDecStmt:
			v.change(at, x.X)
		case *ast.UnaryExpr:
			if x.Op == token.AND {
				v.change(at, x.X)
			}
		case *ast.SelectorExpr:
			// a method with a pointer receiver takes the address of the variable
			if s := info.Selections[x]; s != nil && s.Kind() != types.FieldVal {
				if sig, ok := s.Obj().Type().(*types.Signature); ok && sig.Recv() != nil {
					_, pointer := sig.Recv().Type().(*types.Pointer)
					if t := info.TypeOf(x.X); pointer && !(t != nil && isPointer(t)) {
						v.change(at, x.X)
					}
				}
			}
		case *ast.SliceExpr:
			// a slice of an array is a way to change it
			if t := info.TypeOf(x.X); t != nil {
				if _, array := t.Underlying().(*types.Array); array {
					v.change(at, x.X)
				}
			}
		}
		return true
	})
}

func isMap(t types.Type) bool {
	_, ok := t.Underlying().(*types.Map)
	return ok
}

// variableOf is the record of the variable a name means, or nil.
func (v *values) variableOf(at *place, id *ast.Ident) *variable {
	obj := at.p.TypesInfo.ObjectOf(id)
	if _, ok := obj.(*types.Var); !ok {
		return nil
	}
	if v.variables[obj] == nil {
		v.variables[obj] = &variable{at: at}
	}
	return v.variables[obj]
}

// give records that `left` is given `value` by `tok`. A part of a variable that
// is given a value changes the variable.
func (v *values) give(at *place, left ast.Expr, value given, tok token.Token) {
	id, ok := unparen(left).(*ast.Ident)
	if !ok {
		v.change(at, left)
		return
	}
	found := v.variableOf(at, id)
	if found == nil {
		return
	}
	if at.p.TypesInfo.Defs[id] != nil {
		found.declared = true
	}
	if tok != token.DEFINE && tok != token.ASSIGN {
		found.changed = true
		return
	}
	found.values = append(found.values, value)
}

// change records that the variable `e` is a part of gets a value from elsewhere.
func (v *values) change(at *place, e ast.Expr) {
	for {
		switch x := e.(type) {
		case *ast.ParenExpr:
			e = x.X
		case *ast.SelectorExpr:
			e = x.X
		case *ast.IndexExpr:
			e = x.X
		case *ast.SliceExpr:
			e = x.X
		case *ast.StarExpr:
			e = x.X
		case *ast.Ident:
			if found := v.variableOf(at, x); found != nil {
				found.changed = true
			}
			return
		default:
			return
		}
	}
}

// calledFunc is the function or method that a call names, or nil.
func calledFunc(p *packages.Package, call *ast.CallExpr) *types.Func {
	var id *ast.Ident
	switch fun := unparen(call.Fun).(type) {
	case *ast.Ident:
		id = fun
	case *ast.SelectorExpr:
		id = fun.Sel
	default:
		return nil
	}
	fn, _ := p.TypesInfo.Uses[id].(*types.Func)
	return fn
}

// builtin is the name of the builtin function that a call names, or "".
func builtin(p *packages.Package, call *ast.CallExpr) string {
	if id, ok := unparen(call.Fun).(*ast.Ident); ok {
		if b, ok := p.TypesInfo.Uses[id].(*types.Builtin); ok {
			return b.Name()
		}
	}
	return ""
}

func constantText(p *packages.Package, e ast.Expr) (string, bool) {
	tv, ok := p.TypesInfo.Types[e]
	if !ok || tv.Value == nil || tv.Value.Kind() != constant.String {
		return "", false
	}
	return constant.StringVal(tv.Value), true
}

func (v *values) parent(at *place, n ast.Node) ast.Node {
	parents := v.parents[at]
	if parents == nil {
		parents = map[ast.Node]ast.Node{}
		var stack []ast.Node
		ast.Inspect(at.file, func(n ast.Node) bool {
			if n == nil {
				stack = stack[:len(stack)-1]
				return true
			}
			if len(stack) > 0 {
				parents[n] = stack[len(stack)-1]
			}
			stack = append(stack, n)
			return true
		})
		v.parents[at] = parents
	}
	return parents[n]
}

// ------------------------------------------------------ the texts of an expression

// binding is the call that gives a function its arguments.
type binding struct {
	call *ast.CallExpr
	at   *place
}

// bindings are the calls that are open. A function is bound once at most.
type bindings map[*function]binding

func (b bindings) with(fn *function, call *ast.CallExpr, at *place) bindings {
	out := bindings{fn: {call, at}}
	for f, c := range b {
		out[f] = c
	}
	return out
}

// answer is what an expression can be: each of `texts` and, when `fresh`, a path
// in a directory that the run itself makes. Or it depends on a parameter of
// `needs`, which no call is bound to; or the source does not bound it, because
// of what stands at `unbounded`.
type answer struct {
	texts     []string
	fresh     bool
	needs     *function
	unbounded token.Pos
	below     bool // what is unbounded is sure not to lead up, see stays
}

func (r answer) known() bool { return r.needs == nil && r.unbounded == token.NoPos }

func text(s string) answer { return answer{texts: []string{s}} }

// mostTexts is where an expression with many values counts as unbounded.
const mostTexts = 2000

func either(r, s answer) answer {
	below := r.stays() && s.stays()
	r.below, s.below = below, below
	if r.unbounded != token.NoPos || (r.needs != nil && s.unbounded == token.NoPos) {
		return r
	}
	if !s.known() {
		return s
	}
	out := answer{fresh: r.fresh || s.fresh}
	seen := map[string]bool{}
	for _, t := range append(append([]string(nil), r.texts...), s.texts...) {
		if !seen[t] {
			seen[t] = true
			out.texts = append(out.texts, t)
		}
	}
	return out
}

// of answers what `e`, or the part of it that `part` leads to, can be. `open` are
// the variables whose values are being read: one that needs itself is unbounded.
func (v *values) of(at *place, e ast.Expr, part []string, bound bindings, open map[types.Object]bool) answer {
	unbounded := answer{unbounded: e.Pos()}
	v.steps--
	if v.steps < 0 {
		return unbounded
	}
	if len(part) == 0 {
		if s, ok := constantText(at.p, e); ok {
			return text(s)
		}
	}
	switch x := e.(type) {
	case *ast.ParenExpr:
		return v.of(at, x.X, part, bound, open)
	case *ast.BinaryExpr:
		if x.Op == token.ADD && len(part) == 0 {
			return v.sum(e, v.of(at, x.X, nil, bound, open), v.of(at, x.Y, nil, bound, open))
		}
	case *ast.Ident:
		return v.ofName(at, x, part, bound, open)
	case *ast.SelectorExpr:
		s := at.p.TypesInfo.Selections[x]
		if s != nil && s.Kind() == types.FieldVal && len(s.Index()) == 1 && !s.Indirect() {
			return v.of(at, x.X, append([]string{"." + x.Sel.Name}, part...), bound, open)
		}
	case *ast.IndexExpr:
		return v.ofIndex(at, x, part, bound, open)
	case *ast.CompositeLit:
		return v.ofLiteral(at, x, part, bound, open)
	case *ast.CallExpr:
		return v.ofCall(at, x, 0, true, part, bound, open)
	}
	return unbounded
}

// ofIndex: list[i] is any element of the list. A key that a map does not have
// gives the zero value.
func (v *values) ofIndex(at *place, x *ast.IndexExpr, part []string, bound bindings, open map[types.Object]bool) answer {
	t := at.p.TypesInfo.TypeOf(x.X)
	if t == nil {
		return answer{unbounded: x.Pos()}
	}
	switch t.Underlying().(type) {
	case *types.Slice, *types.Array, *types.Map:
	default:
		return answer{unbounded: x.Pos()}
	}
	out := v.of(at, x.X, append([]string{element}, part...), bound, open)
	if isMap(t) {
		out = either(out, zero(x, part))
	}
	return out
}

// zero is `part` of a value that the source does not write.
func zero(at ast.Expr, part []string) answer {
	for _, step := range part {
		if step == element || step == mapKey {
			return answer{unbounded: at.Pos()}
		}
	}
	return text("")
}

func (v *values) sum(e ast.Expr, x, y answer) answer {
	if !x.known() || !y.known() {
		out := either(x.unknown(), y.unknown())
		out.below = out.below && !anyDot(x.texts) && !anyDot(y.texts)
		return out
	}
	if y.fresh || (x.fresh && (anyClimbs(y.texts) || anyDot(y.texts))) || len(x.texts)*len(y.texts) > mostTexts {
		return answer{unbounded: e.Pos()}
	}
	out := answer{fresh: x.fresh}
	for _, s := range x.texts {
		for _, t := range y.texts {
			added, ok := addTexts(s, t)
			if !ok {
				return answer{unbounded: e.Pos()}
			}
			out.texts = append(out.texts, added)
		}
	}
	return out
}

func (v *values) ofName(at *place, id *ast.Ident, part []string, bound bindings, open map[types.Object]bool) answer {
	unbounded := answer{unbounded: id.Pos()}
	obj, ok := at.p.TypesInfo.Uses[id].(*types.Var)
	if !ok || open[obj] || !v.onlyRead(obj, part) {
		return unbounded
	}
	found := v.variables[obj]
	if par, ok := v.params[obj]; ok {
		if found != nil && (found.changed || len(found.values) > 0) {
			return unbounded
		}
		call, ok := bound[par.fn]
		if !ok {
			return answer{needs: par.fn}
		}
		if call.call.Ellipsis != token.NoPos || len(call.call.Args) != len(par.fn.params) {
			return answer{unbounded: call.call.Pos()}
		}
		return v.of(call.at, call.call.Args[par.index], part, bound, open)
	}
	// a variable of a package may be set by any file, and by the linker
	if found == nil || !found.declared || found.changed || obj.Parent() == obj.Pkg().Scope() {
		return unbounded
	}
	opened := map[types.Object]bool{obj: true}
	for o := range open {
		opened[o] = true
	}
	var out answer
	for _, value := range found.values {
		out = either(out, v.ofGiven(found.at, obj, value, part, bound, opened))
	}
	return out
}

func (v *values) ofGiven(at *place, obj types.Object, value given, part []string, bound bindings, open map[types.Object]bool) answer {
	if value.expr == nil { // var x string
		if len(part) == 0 {
			return text("")
		}
		return answer{unbounded: obj.Pos()}
	}
	if value.step != "" {
		return v.of(at, value.expr, append([]string{value.step}, part...), bound, open)
	}
	if value.result < 0 {
		return v.of(at, value.expr, part, bound, open)
	}
	switch x := unparen(value.expr).(type) {
	case *ast.CallExpr:
		return v.ofCall(at, x, value.result, false, part, bound, open)
	case *ast.IndexExpr:
		if value.result == 0 { // x, ok := m[key]
			return v.ofIndex(at, x, part, bound, open)
		}
	}
	return answer{unbounded: value.expr.Pos()}
}

// onlyRead: a list or a map is shared by all who hold it, so its elements are
// known only when nobody else gets it. More than one such step is not followed.
func (v *values) onlyRead(obj types.Object, part []string) bool {
	shared := 0
	for _, step := range part {
		if step == element || step == mapKey {
			shared++
		}
	}
	if shared == 0 {
		return true
	}
	if shared > 1 || (part[0] != element && part[0] != mapKey) {
		return false
	}
	for _, u := range v.uses[obj] {
		switch x := v.parent(u.at, u.id).(type) {
		case *ast.RangeStmt:
			if x.X != u.id {
				return false
			}
		case *ast.CallExpr:
			if name := builtin(u.at.p, x); name != "len" && name != "cap" {
				return false
			}
		case *ast.IndexExpr:
			if x.X != u.id {
				return false
			}
		case *ast.AssignStmt:
			if !containsExpr(x.Lhs, u.id) {
				return false
			}
		default:
			return false
		}
	}
	return true
}

func containsExpr(list []ast.Expr, e ast.Expr) bool {
	for _, x := range list {
		if x == e {
			return true
		}
	}
	return false
}

func (v *values) ofLiteral(at *place, lit *ast.CompositeLit, part []string, bound bindings, open map[types.Object]bool) answer {
	unbounded := answer{unbounded: lit.Pos()}
	t := at.p.TypesInfo.TypeOf(lit)
	if t == nil || len(part) == 0 {
		return unbounded
	}
	var out answer
	switch under := t.Underlying().(type) {
	case *types.Slice, *types.Array, *types.Map:
		if part[0] != element && part[0] != mapKey {
			return unbounded
		}
		_, isMap := under.(*types.Map)
		_, gaps := under.(*types.Array) // elements that the literal leaves out
		for _, item := range lit.Elts {
			if kv, ok := item.(*ast.KeyValueExpr); ok {
				gaps = gaps || !isMap
				item = kv.Value
				if part[0] == mapKey {
					item = kv.Key
				}
			}
			out = either(out, v.of(at, item, part[1:], bound, open))
		}
		if gaps {
			out = either(out, zero(lit, part[1:]))
		}
		return out
	case *types.Struct:
		for i, item := range lit.Elts {
			if kv, ok := item.(*ast.KeyValueExpr); ok {
				if name, ok := kv.Key.(*ast.Ident); ok && "."+name.Name == part[0] {
					return v.of(at, kv.Value, part[1:], bound, open)
				}
			} else if i < under.NumFields() && "."+under.Field(i).Name() == part[0] {
				return v.of(at, item, part[1:], bound, open)
			}
		}
		if len(part) == 1 {
			return text("")
		}
	}
	return unbounded
}

// ofCall answers what result `result` of a call can be; `only` says that the call
// stands for one value.
func (v *values) ofCall(at *place, call *ast.CallExpr, result int, only bool, part []string, bound bindings, open map[types.Object]bool) answer {
	unbounded := answer{unbounded: call.Pos()}
	arg := func(i int) answer { return v.of(at, call.Args[i], part, bound, open) }
	if tv := at.p.TypesInfo.Types[call.Fun]; tv.IsType() {
		if from := at.p.TypesInfo.TypeOf(call.Args[0]); from != nil && isString(from) && isString(tv.Type) {
			return arg(0)
		}
		return unbounded
	}
	fn := calledFunc(at.p, call)
	if fn == nil || fn.Pkg() == nil || result > 0 && len(part) > 0 {
		return unbounded
	}
	name := fn.Pkg().Path() + "." + fn.Name()
	switch {
	case name == "testing.TempDir" && v.isTestsOwn(at, call):
		return answer{fresh: true}
	case (name == "os.MkdirTemp" || name == "io/ioutil.TempDir") && result == 0 && !only:
		if s, ok := constantText(at.p, call.Args[0]); ok && s == "" {
			return answer{fresh: true}
		}
		if r := arg(0); r.known() && r.fresh && len(r.texts) == 0 {
			return r
		}
		return unbounded
	case name == "path/filepath.Abs" && result == 0 && !only:
		r := arg(0)
		if !r.known() {
			return r
		}
		out := answer{fresh: r.fresh}
		for _, s := range r.texts {
			out.texts = append(out.texts, absolute(s))
		}
		return out
	case pathJoins[name] && call.Ellipsis == token.NoPos:
		return v.join(call, arg)
	case pathChanges[name] != nil:
		r := arg(0)
		if !r.known() || r.fresh && name != "path/filepath.Clean" {
			if r.known() {
				return unbounded
			}
			r.below = false
			return r
		}
		out := answer{fresh: r.fresh}
		for _, s := range r.texts {
			changed, ok := changePath(name, s)
			if !ok {
				return unbounded
			}
			out.texts = append(out.texts, changed)
		}
		return out
	}
	return v.ofResult(at, call, fn, result, only, part, bound, open)
}

func isString(t types.Type) bool {
	b, ok := t.Underlying().(*types.Basic)
	return ok && b.Info()&types.IsString != 0
}

var pathJoins = map[string]bool{"path/filepath.Join": true, "path.Join": true}

// pathChanges are the functions that make one path of another.
var pathChanges = map[string]func(string) string{
	"path/filepath.Clean":     filepath.Clean,
	"path/filepath.Dir":       filepath.Dir,
	"path/filepath.Base":      filepath.Base,
	"path/filepath.FromSlash": filepath.FromSlash,
	"path/filepath.ToSlash":   filepath.ToSlash,
}

// join is what filepath.Join makes of its arguments. Below a directory that the
// run makes a computed name is no matter: how far that directory is from the
// module is nowhere in the source. The name has to stay below, see scratch.go.
func (v *values) join(call *ast.CallExpr, arg func(int) answer) answer {
	if len(call.Args) == 0 {
		return text("")
	}
	out := arg(0)
	for i := 1; i < len(call.Args); i++ {
		next := arg(i)
		if out.known() && out.fresh && len(out.texts) == 0 {
			if next.needs != nil {
				return next
			}
			if !next.stays() {
				return answer{unbounded: call.Args[i].Pos()}
			}
			continue
		}
		if !out.known() || !next.known() {
			return either(out.unknown(), next.unknown())
		}
		if next.fresh || (out.fresh && anyClimbs(next.texts)) || len(out.texts)*len(next.texts) > mostTexts {
			return answer{unbounded: call.Args[i].Pos()}
		}
		var texts []string
		for _, s := range out.texts {
			for _, t := range next.texts {
				joined, ok := joinPaths(s, t)
				if !ok {
					return answer{unbounded: call.Args[i].Pos()}
				}
				texts = append(texts, joined)
			}
		}
		out.texts = texts
	}
	return out
}

// ofResult answers what a function of the module returns.
func (v *values) ofResult(at *place, call *ast.CallExpr, fn *types.Func, result int, only bool, part []string, bound bindings, open map[types.Object]bool) answer {
	unbounded := answer{unbounded: call.Pos()}
	id, ok := v.idOf(fn)
	if !ok || v.functions[id] == nil {
		unbounded.below = len(part) == 0 && v.staysBelow(at, call, fn)
		return unbounded
	}
	callee := v.functions[id]
	if _, again := bound[callee]; again || callee.decl.Type.Results == nil {
		return unbounded
	}
	for _, field := range callee.decl.Type.Results.List {
		if len(field.Names) > 0 { // a named result has values that no return shows
			return unbounded
		}
	}
	inside := bound.with(callee, call, at)
	var out answer
	for _, ret := range callee.returns {
		if result >= len(ret.Results) || (only && len(ret.Results) != 1) || (!only && len(ret.Results) == 1) {
			return unbounded
		}
		out = either(out, v.of(callee.at, ret.Results[result], part, inside, open))
	}
	return out
}
