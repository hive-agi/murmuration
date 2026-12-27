package main

import (
	"go/types"
	"sort"
	"strings"
)

// implementsEdges: an interface method and a concrete method that satisfies it
// reach each other, both ways, as protocols do in the Clojure adapter. A
// caller of the interface method may land in any implementation, so a change
// of one implementation moves the interface method and its callers.
//
// Comparands are texts, not type objects: go/packages hands the plain package
// and its test variant as different type objects, so types.Implements between
// a concrete type of one package and an interface of another is false when a
// signature names a type of the interface's package. A concrete type (T or
// *T) implements an interface when its method set, embedded methods included,
// holds every method of the interface by name and by signature text with full
// package paths. A generic type or a generic interface is compared by name
// only, since its type parameters have no common spelling.
func (a *analyzer) implementsEdges() {
	type iface struct {
		id   string
		name string
		t    *types.Interface
		gen  bool
	}
	type concrete struct {
		id  string
		t   *types.Named
		gen bool
	}
	var interfaces []iface
	var concretes []concrete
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
			gen := n.TypeParams().Len() > 0
			if it, isIface := n.Underlying().(*types.Interface); isIface {
				it = it.Complete()
				if it.NumMethods() == 0 {
					continue
				}
				interfaces = append(interfaces, iface{id: "go:" + path + "." + name, name: name, t: it, gen: gen})
				continue
			}
			concretes = append(concretes, concrete{id: "go:" + path + "." + name, t: n, gen: gen})
		}
	}
	for _, i := range interfaces {
		imethods := interfaceMethods(i.t)
		for _, c := range concretes {
			if c.id == i.id {
				continue
			}
			if !a.implementsIface(c.t, i.t, c.gen || i.gen, imethods) {
				continue
			}
			a.addEdge(edge(i.id, c.id, "implements"))
			a.addEdge(edge(c.id, i.id, "implements"))
			for name, isig := range imethods {
				fn := methodInSet(c.t, name)
				if fn == nil || !a.sigMatch(isig, fn, c.gen || i.gen) {
					continue
				}
				// the subject of the method found in the method set: for a
				// promoted method that is the embedded type's method, which
				// is the subject that declares it
				cid, ok := a.objectID(fn)
				if !ok {
					continue
				}
				mid := i.id + "." + name
				if !a.hasSubjectID(mid) || !a.hasSubjectID(cid) {
					continue
				}
				a.addEdge(edge(mid, cid, "implements"))
				a.addEdge(edge(cid, mid, "implements"))
			}
		}
	}
}

// interfaceMethods is the method set of an interface: every method the
// interface holds, its embedded interfaces included, by name.
func interfaceMethods(t *types.Interface) map[string]*types.Signature {
	out := map[string]*types.Signature{}
	for i := 0; i < t.NumMethods(); i++ {
		m := t.Method(i)
		if sig, ok := m.Type().(*types.Signature); ok {
			out[m.Name()] = sig
		}
	}
	return out
}

// implementsIface: does the method set of T (or *T) hold every method of the
// interface, by name and by signature text, or by name only when generic?
func (a *analyzer) implementsIface(t *types.Named, it *types.Interface, gen bool, imethods map[string]*types.Signature) bool {
	for name, isig := range imethods {
		fn := methodInSet(t, name)
		if fn == nil {
			return false
		}
		if !a.sigMatch(isig, fn, gen) {
			return false
		}
	}
	return true
}

// methodInSet is the method a named type's method set has under name, the
// pointer method set included, embedded methods promoted into it.
func methodInSet(t *types.Named, name string) *types.Func {
	ms := types.NewMethodSet(types.NewPointer(t))
	for i := 0; i < ms.Len(); i++ {
		if ms.At(i).Obj().Name() != name {
			continue
		}
		if fn, ok := ms.At(i).Obj().(*types.Func); ok {
			return fn
		}
	}
	return nil
}

// sigMatch compares two signatures by their shape, without parameter or
// result names: Save(o Order) and Save(order Order) are the same method. A
// generic type or interface gives type parameters no common spelling, so the
// name alone is compared then.
func (a *analyzer) sigMatch(iface *types.Signature, fn *types.Func, gen bool) bool {
	if gen {
		return true
	}
	sig, ok := fn.Type().(*types.Signature)
	if !ok {
		return false
	}
	return a.fullSigText(iface) == a.fullSigText(sig)
}

// fullSigText is a signature written with full package paths and without
// parameter or result names, so two type objects of the same package compare
// equal and differently named parameters still match.
func (a *analyzer) fullSigText(sig *types.Signature) string {
	return namelessSigText(sig)
}

// sortNames is a stable order for diagnostics.
func sortNames(m map[string]*types.Signature) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

var _ = strings.TrimSpace
