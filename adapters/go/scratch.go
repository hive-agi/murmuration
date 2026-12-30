package main

import (
	"go/ast"
	"go/types"
	"regexp"
	"strings"
)

// This file answers whether a computed name stays below the directory it is
// joined to. One that is not known may lead from a temporary directory back
// into the module.

// stays answers whether a path of these texts is sure not to lead up.
func (r answer) stays() bool {
	switch {
	case r.needs != nil:
		return false
	case !r.known():
		return r.below
	}
	return !r.fresh && !anyClimbs(r.texts)
}

// unknown is the answer without its texts: what it says of a part of a path.
func (r answer) unknown() answer {
	return answer{needs: r.needs, unbounded: r.unbounded, below: r.stays()}
}

func anyClimbs(texts []string) bool {
	for _, t := range texts {
		if strings.Contains(t, "..") {
			return true
		}
	}
	return false
}

// anyDot answers whether "." is a whole element of one of the paths: a text that
// is put beside it can make ".." of it.
func anyDot(texts []string) bool {
	for _, t := range texts {
		for _, element := range strings.Split(t, "/") {
			if element == "." {
				return true
			}
		}
	}
	return false
}

// staysBelow answers whether the text that a call of `fn`, no function of the
// module, makes is sure not to lead up: the name of a top-level test, the name
// of an entry of a directory, or a text with numbers in it.
func (v *values) staysBelow(at *place, call *ast.CallExpr, fn *types.Func) bool {
	switch fn.Pkg().Path() + "." + fn.Name() {
	case "testing.Name":
		return v.ofTopLevelTest(at, call)
	case "io/fs.Name", "strconv.Itoa":
		return true
	case "fmt.Sprintf":
		format, ok := constantText(at.p, call.Args[0])
		return ok && len(call.Args) > 1 && plainFormat(format) && allNumbers(at, call.Args[1:])
	}
	return false
}

var verb = regexp.MustCompile(`%[^a-zA-Z%]*[a-zA-Z%]`)

// plainFormat: no verb of the format can print a dot or nothing at all.
func plainFormat(format string) bool {
	verbs := verb.FindAllString(format, -1)
	for _, v := range verbs {
		if strings.ContainsAny(v[1:], ".c%*") {
			return false
		}
	}
	rest := []string{verb.ReplaceAllString(format, "")}
	return len(verbs) > 0 && !anyClimbs(rest) && !anyDot([]string{format})
}

func allNumbers(at *place, args []ast.Expr) bool {
	for _, arg := range args {
		t := at.p.TypesInfo.TypeOf(arg)
		if t == nil {
			return false
		}
		b, ok := types.Unalias(t).(*types.Basic)
		if !ok || b.Info()&types.IsInteger == 0 {
			return false
		}
	}
	return true
}

// ofTopLevelTest answers whether the call t.Name() asks the parameter of a test
// function that only go test calls. The name of a subtest can be any text.
func (v *values) ofTopLevelTest(at *place, call *ast.CallExpr) bool {
	fun, ok := unparen(call.Fun).(*ast.SelectorExpr)
	if !ok {
		return false
	}
	t, ok := unparen(fun.X).(*ast.Ident)
	if !ok {
		return false
	}
	obj := at.p.TypesInfo.Uses[t]
	if given := v.variables[obj]; given != nil && (given.changed || len(given.values) > 0) {
		return false
	}
	for n := v.parent(at, call); n != nil; n = v.parent(at, n) {
		switch x := n.(type) {
		case *ast.FuncLit:
			return false
		case *ast.FuncDecl:
			fn, ok := at.p.TypesInfo.Defs[x.Name].(*types.Func)
			if !ok || !strings.HasSuffix(at.rel, "_test.go") || !isTestFuncName(fn.Name()) {
				return false
			}
			sig, ok := fn.Type().(*types.Signature)
			id, known := v.idOf(fn)
			return ok && known && isTestSignature(fn.Name(), sig) && len(v.idUses[id]) == 0 &&
				sig.Params().Len() == 1 && sig.Params().At(0) == obj
		}
	}
	return false
}

func isPointer(t types.Type) bool {
	_, ok := t.Underlying().(*types.Pointer)
	return ok
}
