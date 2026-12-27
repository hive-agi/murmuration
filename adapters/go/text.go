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
)

// text helpers: the interface text and the body text of a subject, and the
// reading of a file of the module.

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
		// an unreadable .go file ends the run with an error (S8): an empty
		// text would silently drop the file's subjects and edges
		if a.textErr == nil {
			a.textErr = err
		}
		return ""
	}
	a.texts[rel] = string(b)
	return a.texts[rel]
}

func (a *analyzer) offset(p token.Pos) int { return a.fset.Position(p).Offset }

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
// its signature, with no body. A generic function or a generic method carries
// its type parameters with their constraints (S4): types.TypeString leaves them
// out, so two generic boxes over any and over comparable would read the same.
func (a *analyzer) sigText(self string, sig *types.Signature) string {
	text := types.TypeString(sig, a.qualifier(self))
	params := sig.TypeParams()
	if params.Len() == 0 {
		params = sig.RecvTypeParams()
	}
	if params.Len() == 0 {
		return text
	}
	if !strings.HasPrefix(text, "func") {
		return text
	}
	return "func" + a.typeParamsText(self, params) + strings.TrimPrefix(text, "func")
}

// typeParamsText renders a type parameter list with constraints: "[T any, K comparable]".
// The empty interface constraint is spelled any, as Go does.
func (a *analyzer) typeParamsText(self string, params *types.TypeParamList) string {
	parts := make([]string, 0, params.Len())
	for i := 0; i < params.Len(); i++ {
		tp := params.At(i)
		parts = append(parts, tp.Obj().Name()+" "+a.constraintText(self, tp))
	}
	return "[" + strings.Join(parts, ", ") + "]"
}

// constraintText is the text of a type parameter's constraint: any for the
// empty interface, comparable for comparable, the type itself for a single
// embedded interface or name, otherwise the interface's type text.
func (a *analyzer) constraintText(self string, tp *types.TypeParam) string {
	c := tp.Constraint()
	if it, ok := types.Unalias(c).Underlying().(*types.Interface); ok {
		it = it.Complete()
		if it.NumMethods() == 0 && it.NumEmbeddeds() == 0 {
			if it.IsComparable() {
				return "comparable"
			}
			return "any"
		}
		if it.NumMethods() == 0 && it.NumEmbeddeds() == 1 {
			return a.typeStr(self, it.EmbeddedType(0))
		}
	}
	return a.typeStr(self, c)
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
	if named, ok := t.(*types.Named); ok && named.TypeParams().Len() > 0 {
		b.WriteString(a.typeParamsText(self, named.TypeParams()))
	}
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

func first(xs []string) string {
	if len(xs) == 0 {
		return ""
	}
	return xs[0]
}

// outside is the text of a file outside every span, trimmed: the package
// text. Bodies, interfaces and spans are hashed as their own subjects.
func outside(text string, spans []span) string {
	if len(spans) == 0 {
		return cleanText(text)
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
	return cleanText(b.String())
}

// bareKeywordLines are the lines a removed declaration leaves behind: the
// keyword of a type, var or const declaration and the parens of a grouped one
// stay in the file outside the spans its subjects cover. They hold no
// declaration and no statement, so they do not move the package.
var bareKeywordLines = map[string]bool{
	"type": true, "type (": true,
	"var": true, "var (": true,
	"const": true, "const (": true,
	"(": true, ")": true,
}

// cleanText drops blank lines, trailing space and the keyword and paren lines a
// removed declaration leaves behind, so neither whitespace around a span nor
// adding a declaration to another file moves the package. Comments are already
// blanked out of the text by stripComments, which knows a raw string from a
// comment.
func cleanText(s string) string {
	lines := strings.Split(s, "\n")
	out := make([]string, 0, len(lines))
	for _, line := range lines {
		t := strings.TrimRight(line, " \t")
		trimmed := strings.TrimSpace(t)
		if trimmed == "" || bareKeywordLines[trimmed] {
			continue
		}
		out = append(out, t)
	}
	return strings.Join(out, "\n")
}
