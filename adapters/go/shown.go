package main

import (
	"go/ast"
	"go/token"
	"go/types"

	"golang.org/x/tools/go/packages"
)

// This file answers whether a text that is printed is only shown: whether its
// type prints it without code of its own, and whether the test that shows it is
// one of the package testing.

// printsPlainly answers whether fmt prints a value of this type without calling
// a method of it. What an interface holds is not known.
func printsPlainly(t types.Type, open []types.Type) bool {
	if t == nil {
		return false
	}
	t = types.Unalias(t)
	for _, o := range open {
		if types.Identical(o, t) {
			return true
		}
	}
	open = append(open, t)
	for _, name := range []string{"String", "Error", "Format", "GoString"} {
		if obj, _, _ := types.LookupFieldOrMethod(t, true, nil, name); obj != nil {
			if _, method := obj.(*types.Func); method {
				return false
			}
		}
	}
	switch x := t.Underlying().(type) {
	case *types.Basic:
		return true
	case *types.Slice:
		return printsPlainly(x.Elem(), open)
	case *types.Array:
		return printsPlainly(x.Elem(), open)
	case *types.Pointer:
		return printsPlainly(x.Elem(), open)
	case *types.Map:
		return printsPlainly(x.Key(), open) && printsPlainly(x.Elem(), open)
	case *types.Struct:
		for i := 0; i < x.NumFields(); i++ {
			if !printsPlainly(x.Field(i).Type(), open) {
				return false
			}
		}
		return true
	}
	return false
}

// takesFunction answers whether a call is given a function, which may keep what
// it gets.
func takesFunction(p *packages.Package, call *ast.CallExpr) bool {
	for _, arg := range call.Args {
		t := p.TypesInfo.TypeOf(arg)
		if t == nil {
			return true
		}
		if _, ok := t.Underlying().(*types.Signature); ok {
			return true
		}
	}
	return false
}

func isTruth(t types.Type) bool {
	b, ok := t.Underlying().(*types.Basic)
	return ok && b.Info()&types.IsBoolean != 0
}

// isTestsOwn answers whether a method of a test, such as t.Log, is that of the
// package testing. Behind a testing.TB can stand another type, when the module or
// a library has one.
func (v *values) isTestsOwn(at *place, call *ast.CallExpr) bool {
	fun, ok := unparen(call.Fun).(*ast.SelectorExpr)
	if !ok {
		return false
	}
	s := at.p.TypesInfo.Selections[fun]
	if s == nil {
		return false
	}
	return !types.IsInterface(s.Recv()) || isTestingTB(s.Recv()) && !v.otherTests
}

func isTestingTB(t types.Type) bool {
	n, ok := types.Unalias(t).(*types.Named)
	return ok && n.Obj().Pkg() != nil && n.Obj().Pkg().Path() == "testing" && n.Obj().Name() == "TB"
}

// findOtherTests looks for a type of the module that holds a testing.TB, the only
// way to be one, and for a library that hands one to the module.
func (v *values) findOtherTests(at *place) {
	info := at.p.TypesInfo
	ast.Inspect(at.file, func(n ast.Node) bool {
		switch x := n.(type) {
		case *ast.StructType:
			for _, field := range x.Fields.List {
				if t := info.TypeOf(field.Type); len(field.Names) == 0 && (t == nil || isATest(t)) {
					v.otherTests = true
				}
			}
		case *ast.Ident:
			obj := info.Uses[x]
			if obj == nil || obj.Pkg() == nil || obj.Pkg().Path() == "testing" || v.a.isProject(obj.Pkg().Path()) {
				return true
			}
			if sig, ok := obj.Type().(*types.Signature); ok {
				v.otherTests = v.otherTests || givesTest(sig)
			} else if isATest(obj.Type()) {
				v.otherTests = true
			}
		}
		return true
	})
}

// isATest answers whether a value of this type can stand for a testing.TB: it has
// the method that only the package testing can write.
func isATest(t types.Type) bool {
	set := types.NewMethodSet(t)
	for i := 0; i < set.Len(); i++ {
		if fn := set.At(i).Obj(); fn.Name() == "private" && fn.Pkg() != nil && fn.Pkg().Path() == "testing" {
			return true
		}
	}
	return false
}

// givesTest answers whether a function hands a test to its caller: as a result,
// or to a function that it is given.
func givesTest(sig *types.Signature) bool {
	for i := 0; i < sig.Results().Len(); i++ {
		if isATest(sig.Results().At(i).Type()) {
			return true
		}
	}
	for i := 0; i < sig.Params().Len(); i++ {
		inner, ok := sig.Params().At(i).Type().Underlying().(*types.Signature)
		if !ok {
			continue
		}
		for j := 0; j < inner.Params().Len(); j++ {
			if isATest(inner.Params().At(j).Type()) {
				return true
			}
		}
	}
	return false
}

// findOutput looks whether the file puts another one in the place of the output
// of the process, where the report of the tests goes too: then it can be read.
func (v *values) findOutput(at *place) {
	ast.Inspect(at.file, func(n ast.Node) bool {
		id, ok := n.(*ast.Ident)
		if !ok {
			return true
		}
		obj := at.p.TypesInfo.Uses[id]
		if obj == nil || obj.Pkg() == nil {
			return true
		}
		switch obj.Pkg().Path() + "." + obj.Name() {
		case "syscall.Dup2", "syscall.Dup3", "golang.org/x/sys/unix.Dup2", "golang.org/x/sys/unix.Dup3":
			v.outputIsRead = true
		case "os.Stdout", "os.Stderr":
			var named ast.Expr = id
			if x, ok := v.parent(at, id).(*ast.SelectorExpr); ok && x.Sel == id {
				named = x
			}
			if v.isGiven(at, named) || v.addressTaken(at, named) {
				v.outputIsRead = true
			}
		}
		return true
	})
}

func (v *values) addressTaken(at *place, e ast.Node) bool {
	for {
		switch x := v.parent(at, e).(type) {
		case *ast.ParenExpr:
			e = x
		case *ast.UnaryExpr:
			return x.Op == token.AND
		default:
			return false
		}
	}
}
