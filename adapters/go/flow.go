package main

import (
	"go/ast"
	"go/token"
	"go/types"
	"strings"
)

// This file answers where a text goes: whether it can reach code that nobody
// here reads, which might open the file it names.

type visit struct {
	node ast.Node
	part string
}

// printers take a text and only show it in the report of the test. The output of
// the process and a logger are none: a test can read back what goes there.
var printers = map[string]bool{
	"testing.Log": true, "testing.Logf": true, "testing.Error": true, "testing.Errorf": true,
	"testing.Fatal": true, "testing.Fatalf": true, "testing.Skip": true, "testing.Skipf": true,
}

// writers take the path of what they make. In a directory of the run itself that
// is no file of the module.
var writers = map[string]bool{
	"os.WriteFile": true, "os.Mkdir": true, "os.MkdirAll": true, "io/ioutil.WriteFile": true,
}

// harmless answers whether what stands at `e`, or at `part` of it, is known to go
// nowhere but into a path that a known reader gets, a comparison or a message. A
// known reader answers for its path itself, so the text needs no answer of its
// own. Each case below is a place where all that can happen to the text is
// known; any other place is a use of it. A character of a text counts as the text.
// The parts are those of `values.of`, the outermost first.
func (v *values) harmless(at *place, e ast.Node, part []string, seen map[visit]bool) bool {
	key := visit{e, strings.Join(part, " ")}
	if seen[key] {
		return true // every way from here is looked at already
	}
	seen[key] = true
	whole := len(part) == 0
	switch x := v.parent(at, e).(type) {
	case *ast.ParenExpr, *ast.SliceExpr:
		return v.harmless(at, x, part, seen)
	case *ast.BinaryExpr:
		switch x.Op {
		case token.EQL, token.NEQ, token.LSS, token.LEQ, token.GTR, token.GEQ:
			other := x.X
			if other == e {
				other = x.Y
			}
			return v.harmlessEqual(at, other, part, seen)
		}
		return v.harmless(at, x, part, seen)
	case *ast.SwitchStmt:
		for _, clause := range x.Body.List {
			for _, other := range clause.(*ast.CaseClause).List {
				if !v.harmlessEqual(at, other, part, seen) {
					return false
				}
			}
		}
		return x.Tag == e
	case *ast.CaseClause:
		body := v.parent(at, x)
		s, ok := v.parent(at, body).(*ast.SwitchStmt)
		return ok && s.Tag != nil && v.harmlessEqual(at, s.Tag, part, seen)
	case *ast.ExprStmt:
		return true // a result that nobody takes
	case *ast.CallExpr:
		return v.harmlessArgument(at, x, e, part, seen)
	case *ast.AssignStmt:
		for i, right := range x.Rhs {
			if right == e {
				return len(x.Lhs) == len(x.Rhs) && v.harmlessName(at, x.Lhs[i], part, seen)
			}
		}
		return containsNode(x.Lhs, e) // the variable gets another value
	case *ast.ValueSpec:
		for i, value := range x.Values {
			if value == e {
				return len(x.Names) == len(x.Values) && v.harmlessName(at, x.Names[i], part, seen) &&
					v.harmlessRepeats(at, x, i, part, seen)
			}
		}
	case *ast.RangeStmt:
		if x.X != e {
			return false
		}
		if whole {
			return x.Value == nil || v.harmlessName(at, x.Value, nil, seen)
		}
		if part[0] == mapKey {
			return x.Key == nil || v.harmlessName(at, x.Key, part[1:], seen)
		}
		return part[0] == element && (x.Value == nil || v.harmlessName(at, x.Value, part[1:], seen))
	case *ast.IndexExpr:
		if x.Index == e {
			if t := at.p.TypesInfo.TypeOf(x.Index); t == nil || !isString(t) {
				return !v.isGiven(at, x) && v.harmless(at, x, nil, seen) // a table of characters
			}
			return !v.isGiven(at, x) // what is looked up; a map keeps a new key
		}
		if whole {
			return v.harmless(at, x, nil, seen) // one character
		}
		return part[0] != element || v.harmless(at, x, part[1:], seen)
	case *ast.SelectorExpr:
		s := at.p.TypesInfo.Selections[x]
		if s == nil || s.Kind() != types.FieldVal || whole {
			return false
		}
		if len(s.Index()) != 1 || !strings.HasPrefix(part[0], ".") {
			return false
		}
		return part[0] != "."+x.Sel.Name || v.harmless(at, x, part[1:], seen)
	case *ast.KeyValueExpr:
		lit, ok := v.parent(at, x).(*ast.CompositeLit)
		if !ok {
			return false
		}
		step := v.partOf(at, lit, x)
		if step != "" && !strings.HasPrefix(step, ".") && x.Key == e {
			step = mapKey
		}
		return step != "" && v.harmless(at, lit, append([]string{step}, part...), seen)
	case *ast.CompositeLit:
		step := v.partOf(at, x, e)
		return step != "" && v.harmless(at, x, append([]string{step}, part...), seen)
	case *ast.ReturnStmt:
		return v.harmlessResult(at, x, e, part, seen)
	}
	return false
}

func containsNode(list []ast.Expr, n ast.Node) bool {
	for _, x := range list {
		if x == n {
			return true
		}
	}
	return false
}

// partOf is the step from a literal to `item`, one of the things written in it:
// an element or the name of a field. "" when nothing says which.
func (v *values) partOf(at *place, lit *ast.CompositeLit, item ast.Node) string {
	t := at.p.TypesInfo.TypeOf(lit)
	if t == nil {
		return ""
	}
	switch under := t.Underlying().(type) {
	case *types.Slice, *types.Array, *types.Map:
		return element
	case *types.Struct:
		if kv, ok := item.(*ast.KeyValueExpr); ok {
			if name, ok := kv.Key.(*ast.Ident); ok {
				return "." + name.Name
			}
			return ""
		}
		for i, x := range lit.Elts {
			if x == item && i < under.NumFields() {
				return "." + under.Field(i).Name()
			}
		}
	}
	return ""
}

// harmlessEqual follows a text to what it is compared with: that is the same text
// where they are equal.
func (v *values) harmlessEqual(at *place, other ast.Expr, part []string, seen map[visit]bool) bool {
	if tv := at.p.TypesInfo.Types[other]; tv.Value != nil || tv.IsNil() {
		return true
	}
	return v.harmlessName(at, other, part, seen)
}

// harmlessRepeats follows the text of a constant to the constants below it that
// repeat it without a value of their own.
func (v *values) harmlessRepeats(at *place, spec *ast.ValueSpec, index int, part []string, seen map[visit]bool) bool {
	decl, ok := v.parent(at, spec).(*ast.GenDecl)
	if !ok || decl.Tok != token.CONST {
		return ok
	}
	below := false
	for _, s := range decl.Specs {
		next := s.(*ast.ValueSpec)
		switch {
		case next == spec:
			below = true
		case below && len(next.Values) > 0:
			return true
		case below && (index >= len(next.Names) || !v.harmlessName(at, next.Names[index], part, seen)):
			return false
		}
	}
	return true
}

// harmlessName follows a text that `name` is given: a local variable or a
// constant to each mention of it. A named result goes to the callers without a
// mention, at a return that says nothing.
func (v *values) harmlessName(at *place, name ast.Expr, part []string, seen map[visit]bool) bool {
	id, ok := unparen(name).(*ast.Ident)
	if !ok {
		return false
	}
	if id.Name == "_" {
		return true
	}
	obj := at.p.TypesInfo.ObjectOf(id)
	if obj == nil || obj.Pkg() == nil {
		return false
	}
	if key, ok := v.idOf(obj); ok {
		return v.harmlessUses(v.idUses[key], part, seen)
	}
	if obj.Parent() == obj.Pkg().Scope() || v.results[obj] {
		return false // every file of the package may use it, or a caller gets it
	}
	return v.harmlessUses(v.uses[obj], part, seen)
}

func (v *values) harmlessUses(uses []use, part []string, seen map[visit]bool) bool {
	for _, u := range uses {
		var named ast.Node = u.id
		// a constant of another package is mentioned as name.Constant
		if x, ok := v.parent(u.at, u.id).(*ast.SelectorExpr); ok && x.Sel == u.id {
			named = x
		}
		if !v.harmless(u.at, named, part, seen) {
			return false
		}
	}
	return true
}

// harmlessArgument follows a text into a call.
func (v *values) harmlessArgument(at *place, call *ast.CallExpr, e ast.Node, part []string, seen map[visit]bool) bool {
	index := -1
	for i, arg := range call.Args {
		if arg == e {
			index = i
		}
	}
	if index < 0 {
		return false
	}
	if at.p.TypesInfo.Types[call.Fun].IsType() {
		return v.harmless(at, call, part, seen)
	}
	switch builtin(at.p, call) {
	case "":
	case "len", "cap":
		return true
	default:
		return false
	}
	fn := calledFunc(at.p, call)
	if fn == nil || fn.Pkg() == nil {
		return false
	}
	path := fn.Pkg().Path()
	name := path + "." + fn.Name()
	if r, ok := fileReaders[name]; ok {
		return r.reads(index) && !hasSource(at.p, call, r)
	}
	switch {
	case printers[name]:
		return !v.outputIsRead && v.isTestsOwn(at, call) && printsPlainly(at.p.TypesInfo.TypeOf(call.Args[index]), nil)
	case writers[name]:
		return index == 0 && v.inScratch(at, call.Args[0])
	case name == "path/filepath.Abs":
		return v.harmlessCall(at, call, 0, 2, nil, seen)
	case uncertainReaders[name], uncertainReaderPackages[path]:
		return true // whoever calls it runs on every change
	}
	if sig, ok := fn.Type().(*types.Signature); ok && sig.Recv() == nil && len(part) == 0 && passesOn(path, name) {
		result, given := at.p.TypesInfo.TypeOf(call), at.p.TypesInfo.TypeOf(call.Args[index])
		if result == nil || given == nil || path == "fmt" && !printsPlainly(given, nil) || takesFunction(at.p, call) {
			return false
		}
		if list, ok := result.Underlying().(*types.Slice); ok && isText(list.Elem()) {
			return v.harmless(at, call, []string{element}, seen)
		}
		if isText(result) {
			return v.harmless(at, call, nil, seen)
		}
		if _, list := result.Underlying().(*types.Slice); list || !isText(given) && !isTruth(result) {
			return v.harmless(at, call, nil, seen) // characters
		}
		if typeCarriesText(result, map[types.Type]bool{}) {
			return false
		}
		for i, other := range call.Args { // it is compared with the other texts
			if t := at.p.TypesInfo.TypeOf(other); i != index && (t == nil || isText(t)) &&
				!v.harmlessEqual(at, other, nil, seen) {
				return false
			}
		}
		return true
	}
	return v.harmlessParameter(fn, call, index, part, seen)
}

// passesOn: a function that does nothing with a text but to make its result.
func passesOn(path, name string) bool {
	if path == "fmt" {
		return name == "fmt.Sprintf" || name == "fmt.Sprint" || name == "fmt.Sprintln"
	}
	return pathJoins[name] || pathChanges[name] != nil || nonPathPackages[path]
}

// harmlessParameter follows a text into a function of the module.
func (v *values) harmlessParameter(fn *types.Func, call *ast.CallExpr, index int, part []string, seen map[visit]bool) bool {
	id, ok := v.idOf(fn)
	if !ok || v.functions[id] == nil {
		return false
	}
	callee := v.functions[id]
	last := len(callee.params) - 1
	if sig, ok := fn.Type().(*types.Signature); ok && sig.Variadic() && index >= last {
		index = last
		if call.Ellipsis == token.NoPos {
			part = append([]string{element}, part...)
		}
	}
	if index > last {
		return false
	}
	obj := callee.params[index]
	return obj == nil || v.harmlessUses(v.uses[obj], part, seen)
}

// harmlessResult follows a text that a function of the module returns to each
// of its callers.
func (v *values) harmlessResult(at *place, ret *ast.ReturnStmt, e ast.Node, part []string, seen map[visit]bool) bool {
	index := -1
	for i, result := range ret.Results {
		if result == e {
			index = i
		}
	}
	var decl *ast.FuncDecl
	for n := v.parent(at, ret); n != nil && decl == nil; n = v.parent(at, n) {
		if _, closure := n.(*ast.FuncLit); closure {
			return false
		}
		decl, _ = n.(*ast.FuncDecl)
	}
	if index < 0 || decl == nil {
		return false
	}
	for _, field := range decl.Type.Results.List {
		if len(field.Names) > 0 {
			return false // a deferred closure can read it, or give it on
		}
	}
	id, ok := v.idOf(at.p.TypesInfo.Defs[decl.Name])
	if !ok || v.functions[id] == nil {
		return false
	}
	for _, u := range v.idUses[id] {
		call := v.callOf(u)
		if call == nil || !v.harmlessCall(u.at, call, index, len(ret.Results), part, seen) {
			return false
		}
	}
	return true
}

// harmlessCall follows result `index` of the `count` results of a call.
func (v *values) harmlessCall(at *place, call *ast.CallExpr, index, count int, part []string, seen map[visit]bool) bool {
	if count == 1 {
		return v.harmless(at, call, part, seen)
	}
	switch x := v.parent(at, call).(type) {
	case *ast.AssignStmt:
		return index < len(x.Lhs) && v.harmlessName(at, x.Lhs[index], part, seen)
	case *ast.ValueSpec:
		return index < len(x.Names) && v.harmlessName(at, x.Names[index], part, seen)
	case *ast.ExprStmt:
		return true
	}
	return false
}

// callOf is the call that a mention of a function is, or nil when the function
// is used in another way.
func (v *values) callOf(u use) *ast.CallExpr {
	var fun ast.Node = u.id
	n := v.parent(u.at, fun)
	if x, ok := n.(*ast.SelectorExpr); ok && x.Sel == u.id {
		fun, n = x, v.parent(u.at, x)
	}
	for {
		x, ok := n.(*ast.ParenExpr)
		if !ok {
			break
		}
		fun, n = x, v.parent(u.at, x)
	}
	if call, ok := n.(*ast.CallExpr); ok && call.Fun == fun {
		return call
	}
	return nil
}

// isGiven answers whether a statement gives `e` a value.
func (v *values) isGiven(at *place, e ast.Expr) bool {
	var n ast.Node = e
	for {
		switch x := v.parent(at, n).(type) {
		case *ast.ParenExpr:
			n = x
		case *ast.AssignStmt:
			return containsNode(x.Lhs, n)
		case *ast.IncDecStmt:
			return true
		case *ast.RangeStmt:
			return x.Key == n || x.Value == n
		default:
			return false
		}
	}
}

// inScratch answers whether the path `e` is always in a directory that the run
// itself makes.
func (v *values) inScratch(at *place, e ast.Expr) bool {
	v.steps = mostSteps
	return v.inScratchFrom(at, e, bindings{})
}

func (v *values) inScratchFrom(at *place, e ast.Expr, bound bindings) bool {
	found := v.of(at, e, nil, bound, nil)
	if found.needs == nil {
		return found.known() && found.fresh && len(found.texts) == 0
	}
	for _, u := range v.idUses[found.needs.id] {
		call := v.callOf(u)
		if call == nil || !v.inScratchFrom(at, e, bound.with(found.needs, call, u.at)) {
			return false
		}
	}
	return true
}
