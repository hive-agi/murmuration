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

// cleanText drops blank lines, trailing space and comments, so neither
// whitespace around a span nor a doc comment moves the package. The
// directives the compiler reads stay: //go:..., //export, //line, and any
// comment of a line that holds import "C". A line is cut at the first // that
// is not inside a string or a rune, which is enough for the text outside the
// definitions a subject already holds.
func cleanText(s string) string {
	lines := strings.Split(s, "\n")
	out := make([]string, 0, len(lines))
	keepNext := false
	for _, line := range lines {
		t := strings.TrimRight(line, " \t")
		trimmed := strings.TrimSpace(t)
		if trimmed == "" {
			continue
		}
		if strings.Contains(trimmed, "import \"C\"") {
			out = append(out, t)
			keepNext = false
			continue
		}
		if body, comment, has := splitComment(t); has {
			if keepNext || isDirective(comment) {
				b := strings.TrimRight(body, " \t")
				if strings.TrimSpace(b) == "" {
					out = append(out, comment)
				} else {
					out = append(out, b+" "+comment)
				}
				keepNext = true
				continue
			}
			if b := strings.TrimRight(body, " \t"); strings.TrimSpace(b) != "" {
				out = append(out, b)
			}
			keepNext = false
			continue
		}
		out = append(out, t)
		keepNext = false
	}
	return strings.Join(out, "\n")
}

// splitComment cuts a line at its first // outside a string or a rune literal.
func splitComment(line string) (body, comment string, has bool) {
	inString, inRune, escaped := false, false, false
	for i := 0; i < len(line); i++ {
		c := line[i]
		if escaped {
			escaped = false
			continue
		}
		if c == '\\' && (inString || inRune) {
			escaped = true
			continue
		}
		switch {
		case inString:
			if c == '"' {
				inString = false
			}
		case inRune:
			if c == '\'' {
				inRune = false
			}
		case c == '"':
			inString = true
		case c == '\'':
			inRune = true
		case c == '/' && i+1 < len(line) && line[i+1] == '/':
			return line[:i], line[i:], true
		}
	}
	return line, "", false
}

// isDirective: a comment the compiler reads: //go:..., //export, //line and
// the old //+build form.
func isDirective(comment string) bool {
	for _, prefix := range []string{"//go:", "//export", "//line ", "//+build"} {
		if strings.HasPrefix(comment, prefix) {
			return true
		}
	}
	return false
}
