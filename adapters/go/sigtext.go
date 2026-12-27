package main

import (
	"go/types"
	"strconv"
	"strings"
)

// namelessText renders a type so that two signatures of the same shape compare
// equal: parameter, result and field names are dropped, package paths are
// written in full, and a type is unaliased first so that any and interface{}
// compare equal. Function types nested in a parameter, a result, a field or an
// element are rendered by the same rules.
func namelessText(t types.Type) string {
	t = types.Unalias(t)
	switch x := t.(type) {
	case *types.Basic:
		return x.Name()
	case *types.Named:
		var b strings.Builder
		if x.Obj().Pkg() != nil {
			b.WriteString(x.Obj().Pkg().Path())
			b.WriteString(".")
		}
		b.WriteString(x.Obj().Name())
		if args := x.TypeArgs(); args.Len() > 0 {
			b.WriteString("[")
			for i := 0; i < args.Len(); i++ {
				if i > 0 {
					b.WriteString(", ")
				}
				b.WriteString(namelessText(args.At(i)))
			}
			b.WriteString("]")
		}
		return b.String()
	case *types.Pointer:
		return "*" + namelessText(x.Elem())
	case *types.Slice:
		return "[]" + namelessText(x.Elem())
	case *types.Array:
		return "[" + strconv.FormatInt(x.Len(), 10) + "]" + namelessText(x.Elem())
	case *types.Map:
		return "map[" + namelessText(x.Key()) + "]" + namelessText(x.Elem())
	case *types.Chan:
		switch x.Dir() {
		case types.SendOnly:
			return "chan<- " + namelessText(x.Elem())
		case types.RecvOnly:
			return "<-chan " + namelessText(x.Elem())
		default:
			return "chan " + namelessText(x.Elem())
		}
	case *types.Signature:
		var b strings.Builder
		b.WriteString("func(")
		params := x.Params()
		for i := 0; i < params.Len(); i++ {
			if i > 0 {
				b.WriteString(", ")
			}
			if x.Variadic() && i == params.Len()-1 {
				b.WriteString("...")
				if slice, ok := types.Unalias(params.At(i).Type()).(*types.Slice); ok {
					b.WriteString(namelessText(slice.Elem()))
				} else {
					b.WriteString(namelessText(params.At(i).Type()))
				}
				break
			}
			b.WriteString(namelessText(params.At(i).Type()))
		}
		b.WriteString(")")
		results := x.Results()
		if results != nil && results.Len() > 0 {
			b.WriteString(" (")
			for i := 0; i < results.Len(); i++ {
				if i > 0 {
					b.WriteString(", ")
				}
				b.WriteString(namelessText(results.At(i).Type()))
			}
			b.WriteString(")")
		}
		return b.String()
	case *types.Tuple:
		parts := make([]string, 0, x.Len())
		for i := 0; i < x.Len(); i++ {
			parts = append(parts, namelessText(x.At(i).Type()))
		}
		return "(" + strings.Join(parts, ", ") + ")"
	case *types.Struct:
		parts := make([]string, 0, x.NumFields())
		for i := 0; i < x.NumFields(); i++ {
			field := namelessText(x.Field(i).Type())
			if tag := x.Tag(i); tag != "" {
				field += " " + strconv.Quote(tag)
			}
			parts = append(parts, field)
		}
		return "struct{" + strings.Join(parts, "; ") + "}"
	case *types.Interface:
		x = x.Complete()
		parts := make([]string, 0, x.NumMethods()+x.NumEmbeddeds())
		for i := 0; i < x.NumMethods(); i++ {
			m := x.Method(i)
			parts = append(parts, m.Name()+strings.TrimPrefix(namelessText(m.Type()), "func"))
		}
		for i := 0; i < x.NumEmbeddeds(); i++ {
			parts = append(parts, namelessText(x.EmbeddedType(i)))
		}
		return "interface{" + strings.Join(parts, "; ") + "}"
	case *types.TypeParam:
		return x.Obj().Name()
	}
	return t.String()
}

// namelessSigText is the comparison text of a signature: its shape, with no
// parameter or result names.
func namelessSigText(sig *types.Signature) string {
	return namelessText(sig)
}
