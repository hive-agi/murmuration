package main

import (
	"go/types"
)

// typeShapeEdges: a named type of the module depends on all its methods, the
// promoted ones of embedded types included, and on the types of its fields.
//
// This is what makes reflection sound without an uncertain lookup: Go has no
// lookup of a function or a type by name, so reflection reaches only values
// the program already holds, and whoever makes a value names its type. A test
// that reflects over a value it makes reaches that type, its methods and its
// fields' types through these edges.
func (a *analyzer) typeShapeEdges() {
	for _, path := range sortedPaths(a.pkgs) {
		p := a.pkgs[path]
		if p.Types == nil {
			continue
		}
		scope := p.Types.Scope()
		for _, name := range scope.Names() {
			obj, ok := scope.Lookup(name).(*types.TypeName)
			if !ok || obj.IsAlias() {
				continue
			}
			n, ok := obj.Type().(*types.Named)
			if !ok {
				continue
			}
			if _, isIface := n.Underlying().(*types.Interface); isIface {
				continue
			}
			id := "go:" + path + "." + name
			if !a.hasSubjectID(id) {
				continue
			}
			// every method of the method set: own and promoted
			for mname, entry := range methodSetOf(n) {
				_ = mname
				if entry.id != "" && entry.id != id && a.hasSubjectID(entry.id) {
					a.addEdge(edge(id, entry.id, "uses"))
				}
			}
			// the types of the fields, embedded ones included, and the types
			// they are made of
			if st, ok := n.Underlying().(*types.Struct); ok {
				for i := 0; i < st.NumFields(); i++ {
					a.fieldTypeEdges(id, st.Field(i).Type())
				}
			}
		}
	}
}

// fieldTypeEdges links a type to the project types a field type names, at any
// depth: an element type of a slice, array, map, channel or pointer.
func (a *analyzer) fieldTypeEdges(from string, t types.Type) {
	switch x := types.Unalias(t).(type) {
	case *types.Named:
		if pkg := x.Obj().Pkg(); pkg != nil && a.isProject(pkg.Path()) {
			tid := "go:" + pkg.Path() + "." + x.Obj().Name()
			if tid != from && a.hasSubjectID(tid) {
				a.addEdge(edge(from, tid, "uses"))
			}
		}
		for i := 0; i < x.TypeArgs().Len(); i++ {
			a.fieldTypeEdges(from, x.TypeArgs().At(i))
		}
	case *types.Pointer:
		a.fieldTypeEdges(from, x.Elem())
	case *types.Slice:
		a.fieldTypeEdges(from, x.Elem())
	case *types.Array:
		a.fieldTypeEdges(from, x.Elem())
	case *types.Map:
		a.fieldTypeEdges(from, x.Key())
		a.fieldTypeEdges(from, x.Elem())
	case *types.Chan:
		a.fieldTypeEdges(from, x.Elem())
	}
}
