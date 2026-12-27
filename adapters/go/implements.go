package main

import (
	"go/types"
)

// implementsEdges: an interface method and a concrete method that satisfies it
// reach each other, both ways, as protocols do in the Clojure adapter. A
// caller of the interface method may land in any implementation, so a change
// of one implementation moves the interface method and its callers.
func (a *analyzer) implementsEdges() {
	type iface struct {
		id   string
		name string
		t    *types.Interface
	}
	type named struct {
		id string
		t  *types.Named
	}
	var interfaces []iface
	var concretes []named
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
			if it, isIface := n.Underlying().(*types.Interface); isIface {
				if it.NumExplicitMethods() == 0 {
					continue
				}
				interfaces = append(interfaces, iface{id: "go:" + path + "." + name, name: name, t: it})
				continue
			}
			concretes = append(concretes, named{id: "go:" + path + "." + name, t: n})
		}
	}
	for _, i := range interfaces {
		for _, c := range concretes {
			if c.id == i.id {
				continue
			}
			if !types.Implements(c.t, i.t) && !types.Implements(types.NewPointer(c.t), i.t) {
				continue
			}
			a.addEdge(edge(i.id, c.id, "implements"))
			a.addEdge(edge(c.id, i.id, "implements"))
			for k := 0; k < i.t.NumExplicitMethods(); k++ {
				m := i.t.ExplicitMethod(k)
				fn := concreteMethod(c.t, m.Name())
				if fn == nil {
					continue
				}
				mid := i.id + "." + m.Name()
				cid := c.id + "." + fn.Name()
				a.addEdge(edge(mid, cid, "implements"))
				a.addEdge(edge(cid, mid, "implements"))
			}
		}
	}
}

// concreteMethod is the method a named type has, the pointer method when the
// type holds only that one.
func concreteMethod(t *types.Named, name string) *types.Func {
	for _, tt := range []types.Type{t, types.NewPointer(t)} {
		if obj, _, _ := types.LookupFieldOrMethod(tt, false, t.Obj().Pkg(), name); obj != nil {
			if fn, ok := obj.(*types.Func); ok {
				return fn
			}
		}
	}
	return nil
}
