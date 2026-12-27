package main

import (
	"go/ast"
	"go/types"

	"golang.org/x/tools/go/packages"
)

// nonPathArgPositions answers the 0-based argument indices of a call to the
// strings or bytes package that can never be a path, whatever the call
// returns (Q9): the separator of Split, SplitN, SplitAfter, SplitAfterN,
// SplitSeq, SplitAfterSeq, Join and Cut; the cutset of Trim, TrimLeft,
// TrimRight; the prefix or suffix of TrimPrefix, TrimSuffix, CutPrefix,
// CutSuffix; the old text of Replace and ReplaceAll. The new text of Replace
// and ReplaceAll, the elements of Join and the first argument of all of them
// keep the rule of T3. For strings.NewReplacer every even argument (0, 2, 4
// ...) is old text and never a path; the odd ones keep the rule of T3 (Q9b).
func nonPathArgPositions(p *packages.Package, fun ast.Expr, nargs int) []int {
	ip, name, ok := packageFunc(p, fun)
	if !ok || (ip != "strings" && ip != "bytes") {
		return nil
	}
	switch name {
	case "Split", "SplitN", "SplitAfter", "SplitAfterN", "SplitSeq", "SplitAfterSeq",
		"Join", "Cut", "Trim", "TrimLeft", "TrimRight",
		"TrimPrefix", "TrimSuffix", "CutPrefix", "CutSuffix",
		"Replace", "ReplaceAll":
		return []int{1}
	case "NewReplacer":
		// Q9b: every even argument (0, 2, 4 ...) is old text, never a path;
		// the odd ones keep the rule of T3
		if ip != "strings" {
			return nil
		}
		var positions []int
		for i := 0; i < nargs; i += 2 {
			positions = append(positions, i)
		}
		return positions
	}
	return nil
}

// packageFunc answers the package path and name of a function named by `fun`.
func packageFunc(p *packages.Package, fun ast.Expr) (string, string, bool) {
	var obj types.Object
	switch x := unparen(fun).(type) {
	case *ast.SelectorExpr:
		obj = p.TypesInfo.Uses[x.Sel]
	case *ast.Ident:
		obj = p.TypesInfo.Uses[x]
	}
	fn, ok := obj.(*types.Func)
	if !ok || fn.Pkg() == nil {
		return "", "", false
	}
	return fn.Pkg().Path(), fn.Name(), true
}

// isDotWriteString: is the call a WriteString with exactly the literal "."
// on a strings.Builder or a bytes.Buffer? Such a "." is a piece of a longer
// text, never a path (Q9b).
func isDotWriteString(p *packages.Package, call *ast.CallExpr) bool {
	sel, ok := unparen(call.Fun).(*ast.SelectorExpr)
	if !ok || sel.Sel.Name != "WriteString" || len(call.Args) != 1 {
		return false
	}
	obj := p.TypesInfo.Uses[sel.Sel]
	if obj == nil || obj.Pkg() == nil {
		return false
	}
	switch obj.Pkg().Path() + "." + obj.Name() {
	case "strings.WriteString", "bytes.WriteString":
	default:
		return false
	}
	s, ok := stringLit(call.Args[0])
	return ok && s == "."
}

// markTextSlot marks a string literal in `e` as no path, looking through
// parentheses and a one-argument conversion ([]byte, string, a named string
// type).
func markTextSlot(p *packages.Package, e ast.Expr, skip map[*ast.BasicLit]bool) {
	e = unparen(e)
	switch x := e.(type) {
	case *ast.BasicLit:
		if x.Kind.String() == "STRING" {
			skip[x] = true
		}
	case *ast.CallExpr:
		if len(x.Args) != 1 {
			return
		}
		// a conversion such as []byte(".") or Foo(".") whose operand is
		// text, not a call of a function
		switch unparen(x.Fun).(type) {
		case *ast.ArrayType:
			markTextSlot(p, x.Args[0], skip)
			return
		}
		tv, ok := p.TypesInfo.Types[x.Fun]
		if ok && tv.IsType() {
			markTextSlot(p, x.Args[0], skip)
		}
	}
}
