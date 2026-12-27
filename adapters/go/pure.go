package main

import (
	"go/ast"
	"go/constant"
	"go/types"

	"golang.org/x/tools/go/packages"
)

// pureInit answers whether declaring a package variable runs no code: its
// initializer is pure. Pure is a constant expression (the type checker has a
// Value for it), a literal, a composite literal of pure elements, a function
// literal (not called), a name, a field or a package selector, the address of
// a composite literal, and the sum of pure operands. Everything else calls or
// computes: any conversion that is not constant, a receive, an index, a slice,
// a dereference, a division or a remainder, a type assertion.
//
// A pure initializer still evaluates nothing at run time that could read or
// change the world, so a change of its text moves only the users of the
// variable and not the whole package.
func (a *analyzer) pureInit(p *packages.Package, vs *ast.ValueSpec, name *ast.Ident) bool {
	// match the name to its initializer: with one value and several names, the
	// value belongs to all of them; otherwise by position
	var init ast.Expr
	switch {
	case len(vs.Values) == 0:
		return false
	case len(vs.Values) == len(vs.Names):
		for i, nm := range vs.Names {
			if nm.Name == name.Name {
				init = vs.Values[i]
				break
			}
		}
	case len(vs.Values) == 1:
		init = vs.Values[0]
	}
	if init == nil {
		return false
	}
	return a.pureExpr(p.TypesInfo, init)
}

func (a *analyzer) pureExpr(info *types.Info, e ast.Expr) bool {
	if e == nil {
		return false
	}
	// a constant expression, whatever its shape: the type checker folded it
	if tv, ok := info.Types[e]; ok && tv.Value != nil && tv.Value.Kind() != constant.Unknown {
		return true
	}
	switch x := unparen(e).(type) {
	case *ast.BasicLit:
		return true
	case *ast.FuncLit:
		// a function literal is a value; calling it is not this shape
		return true
	case *ast.Ident:
		return true
	case *ast.SelectorExpr:
		// a package-qualified name is pure; a field selector is pure only on
		// a pure non-pointer operand (a pointer field read may dereference)
		if ident, ok := unparen(x.X).(*ast.Ident); ok {
			if _, isPkg := info.Uses[ident].(*types.PkgName); isPkg {
				return true
			}
		}
		if !a.pureExpr(info, x.X) {
			return false
		}
		tv, ok := info.Types[x.X]
		if !ok || tv.Type == nil {
			return false
		}
		_, isPtr := types.Unalias(tv.Type).Underlying().(*types.Pointer)
		return !isPtr
	case *ast.CompositeLit:
		// a map literal's keys are expressions; a struct literal's keys are
		// field names
		_, isMap := a.typeOf(info, x).Underlying().(*types.Map)
		for _, elt := range x.Elts {
			if kv, ok := elt.(*ast.KeyValueExpr); ok {
				if isMap && !a.pureExpr(info, kv.Key) {
					return false
				}
				if !a.pureExpr(info, kv.Value) {
					return false
				}
				continue
			}
			if !a.pureExpr(info, elt) {
				return false
			}
		}
		return true
	case *ast.UnaryExpr:
		switch x.Op.String() {
		case "&":
			// & of a composite literal is an address, which runs nothing;
			// the literal's own elements are still checked
			lit, isLit := unparen(x.X).(*ast.CompositeLit)
			return isLit && a.pureExpr(info, lit)
		case "+", "-", "!", "^":
			return a.pureExpr(info, x.X)
		}
		return false
	case *ast.BinaryExpr:
		// only + of pure operands is pure; / and % are not, and neither is
		// any other arithmetic
		if x.Op.String() != "+" {
			return false
		}
		return a.pureExpr(info, x.X) && a.pureExpr(info, x.Y)
	}
	// a call, a conversion, a receive, an index, a slice, a type assertion
	return false
}

// typeOf answers the type of an expression, or the empty interface when the
// type information does not know it: callers only ask Underlying for a map.
func (a *analyzer) typeOf(info *types.Info, e ast.Expr) types.Type {
	if tv, ok := info.Types[e]; ok && tv.Type != nil {
		return tv.Type
	}
	return types.Typ[types.Invalid]
}
