package main

import "go/types"

// externalInterfaceEdges: an interface that is not a package-level name of the
// module is no subject of the graph (the built-in error, fmt.Stringer,
// json.Marshaler, sort.Interface, http.Handler, an inline or local interface, a
// type constraint, an interface of another module). Its callers are still real
// callers, so a named type of the module that has a method whose name and
// signature text match a method of such an interface depends on that method: a
// change of the method moves the caller of the interface.
func (a *analyzer) externalInterfaceEdges() {
	external := a.externalInterfaceMethods()
	if len(external) == 0 {
		return
	}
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
			gen := n.TypeParams().Len() > 0
			tid := "go:" + path + "." + name
			if !a.hasSubjectID(tid) {
				continue
			}
			ms := types.NewMethodSet(types.NewPointer(n))
			for i := 0; i < ms.Len(); i++ {
				fn, ok := ms.At(i).Obj().(*types.Func)
				if !ok {
					continue
				}
				sig, ok := fn.Type().(*types.Signature)
				if !ok {
					continue
				}
				if !external.match(fn.Name(), a.fullSigText(sig), gen) {
					continue
				}
				mid, ok := a.objectID(fn)
				if !ok || !a.hasSubjectID(mid) {
					continue
				}
				a.addEdge(edge(tid, mid, "uses"))
			}
		}
	}
}

// ifaceMethodKey is one interface method: its name and its signature text with
// full package paths.
type ifaceMethodKey struct {
	name string
	sig  string
}

type ifaceMethodSet map[ifaceMethodKey]bool

// match: a method matches when its name and signature text are those of an
// interface method; a generic type is matched by name only, since its type
// parameters have no common spelling.
func (m ifaceMethodSet) match(name, sig string, gen bool) bool {
	if m[ifaceMethodKey{name, sig}] {
		return true
	}
	if !gen {
		return false
	}
	for k := range m {
		if k.name == name {
			return true
		}
	}
	return false
}

// externalInterfaceMethods is the method set of every interface that is not a
// package-level interface of the module: all interfaces in the type information
// of the module (inline, local, constraints), those in the scopes of every
// package imported transitively, and the built-in error.
func (a *analyzer) externalInterfaceMethods() ifaceMethodSet {
	out := ifaceMethodSet{}
	seen := map[types.Type]bool{}
	var addType func(t types.Type)
	addIface := func(it *types.Interface) {
		it = it.Complete()
		for i := 0; i < it.NumMethods(); i++ {
			m := it.Method(i)
			sig, ok := m.Type().(*types.Signature)
			if !ok {
				continue
			}
			out[ifaceMethodKey{m.Name(), a.fullSigText(sig)}] = true
		}
	}
	addType = func(t types.Type) {
		if t == nil || seen[t] {
			return
		}
		seen[t] = true
		switch x := t.(type) {
		case *types.Alias:
			addType(types.Unalias(x))
		case *types.Named:
			if it, ok := x.Underlying().(*types.Interface); ok {
				addIface(it)
			}
			for i := 0; i < x.TypeArgs().Len(); i++ {
				addType(x.TypeArgs().At(i))
			}
			for i := 0; i < x.TypeParams().Len(); i++ {
				addType(x.TypeParams().At(i))
			}
		case *types.Interface:
			addIface(x)
			for i := 0; i < x.NumEmbeddeds(); i++ {
				addType(x.EmbeddedType(i))
			}
		case *types.Pointer:
			addType(x.Elem())
		case *types.Slice:
			addType(x.Elem())
		case *types.Array:
			addType(x.Elem())
		case *types.Map:
			addType(x.Key())
			addType(x.Elem())
		case *types.Chan:
			addType(x.Elem())
		case *types.Signature:
			for i := 0; i < x.Params().Len(); i++ {
				addType(x.Params().At(i).Type())
			}
			for i := 0; i < x.Results().Len(); i++ {
				addType(x.Results().At(i).Type())
			}
			for i := 0; i < x.RecvTypeParams().Len(); i++ {
				addType(x.RecvTypeParams().At(i))
			}
			for i := 0; i < x.TypeParams().Len(); i++ {
				addType(x.TypeParams().At(i))
			}
		case *types.Tuple:
			for i := 0; i < x.Len(); i++ {
				addType(x.At(i).Type())
			}
		case *types.Struct:
			for i := 0; i < x.NumFields(); i++ {
				addType(x.Field(i).Type())
			}
		}
	}
	// the built-in error
	if obj := types.Universe.Lookup("error"); obj != nil {
		addType(obj.Type())
	}
	for _, path := range sortedPaths(a.pkgs) {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		if p.Types != nil {
			a.addImportedInterfaces(p.Types, addType, seen)
		}
		for _, tv := range p.TypesInfo.Types {
			addType(tv.Type)
		}
		for _, obj := range p.TypesInfo.Defs {
			if obj != nil && !a.isModuleInterfaceObj(obj) {
				addType(obj.Type())
			}
		}
		for _, obj := range p.TypesInfo.Uses {
			if obj != nil && !a.isModuleInterfaceObj(obj) {
				addType(obj.Type())
			}
		}
	}
	return out
}

// addImportedInterfaces walks the imported packages of a types.Package,
// transitively, and hands the type of every interface name in their scopes to
// addType.
func (a *analyzer) addImportedInterfaces(p *types.Package, addType func(types.Type), seen map[types.Type]bool) {
	visited := map[*types.Package]bool{}
	var walk func(q *types.Package)
	walk = func(q *types.Package) {
		if q == nil || visited[q] {
			return
		}
		visited[q] = true
		scope := q.Scope()
		for _, name := range scope.Names() {
			obj, ok := scope.Lookup(name).(*types.TypeName)
			if !ok {
				continue
			}
			t := obj.Type()
			if n, ok := types.Unalias(t).(*types.Named); ok {
				if _, isIface := n.Underlying().(*types.Interface); !isIface {
					continue
				}
			} else if _, isIface := types.Unalias(t).(*types.Interface); !isIface {
				continue
			}
			addType(t)
		}
		for _, imp := range q.Imports() {
			walk(imp)
		}
	}
	for _, imp := range p.Imports() {
		walk(imp)
	}
}

// isModuleInterfaceObj: is this object a package-level interface of the module?
// Those interfaces are subjects, and their implementations are handled by
// implementsEdges.
func (a *analyzer) isModuleInterfaceObj(obj types.Object) bool {
	tn, ok := obj.(*types.TypeName)
	if !ok || tn.Pkg() == nil || !a.isProject(tn.Pkg().Path()) {
		return false
	}
	n, ok := tn.Type().(*types.Named)
	if !ok {
		return false
	}
	_, isIface := n.Underlying().(*types.Interface)
	return isIface
}
