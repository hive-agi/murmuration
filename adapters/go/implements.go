package main

import (
	"go/types"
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
	var interfaces []ifaceEntry
	var concretes []concreteEntry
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
				interfaces = append(interfaces, ifaceEntry{
					id: "go:" + path + "." + name, gen: gen, methods: interfaceMethods(it),
				})
				continue
			}
			concretes = append(concretes, concreteEntry{
				id: "go:" + path + "." + name, gen: gen, methods: methodSetOf(n),
			})
		}
	}
	for _, i := range interfaces {
		for _, c := range concretes {
			if c.id == i.id {
				continue
			}
			gen := c.gen || i.gen
			if !implementsIface(c.methods, i.methods, gen) {
				continue
			}
			a.addEdge(edge(i.id, c.id, "implements"))
			a.addEdge(edge(c.id, i.id, "implements"))
			for name, isig := range i.methods {
				cm, ok := c.methods[name]
				if !ok || (!gen && cm.sigText != isig.sigText) {
					continue
				}
				mid := i.id + "." + name
				if !a.hasSubjectID(mid) || !a.hasSubjectID(cm.id) {
					continue
				}
				a.addEdge(edge(mid, cm.id, "implements"))
				a.addEdge(edge(cm.id, mid, "implements"))
			}
		}
	}
}

// methodEntry is one method of a type or an interface, with the subject id of
// the function that declares it and the comparison text of its signature,
// both computed once.
type methodEntry struct {
	id      string
	sigText string
}

type ifaceEntry struct {
	id      string
	gen     bool
	methods map[string]methodEntry
}

type concreteEntry struct {
	id      string
	gen     bool
	methods map[string]methodEntry
}

// interfaceMethods is the method set of an interface, its embedded interfaces
// included, by name, each signature text taken once.
func interfaceMethods(t *types.Interface) map[string]methodEntry {
	out := make(map[string]methodEntry, t.NumMethods())
	for i := 0; i < t.NumMethods(); i++ {
		m := t.Method(i)
		sig, ok := m.Type().(*types.Signature)
		if !ok {
			continue
		}
		out[m.Name()] = methodEntry{id: m.Name(), sigText: fullSigText(sig)}
	}
	return out
}

// methodSetOf is the method set of T or *T of a named type, embedded methods
// promoted into it, by name. The id is the subject of the function that
// declares the method: for a promoted method that is the embedded type's
// method, which is the subject that declares it.
func methodSetOf(t *types.Named) map[string]methodEntry {
	ms := types.NewMethodSet(types.NewPointer(t))
	out := make(map[string]methodEntry, ms.Len())
	for i := 0; i < ms.Len(); i++ {
		fn, ok := ms.At(i).Obj().(*types.Func)
		if !ok {
			continue
		}
		sig, ok := fn.Type().(*types.Signature)
		if !ok {
			continue
		}
		id := ""
		if pkg := fn.Pkg(); pkg != nil {
			id = "go:" + pkg.Path() + "." + namedTypeName(sig.Recv().Type()) + "." + fn.Name()
		}
		out[fn.Name()] = methodEntry{id: id, sigText: fullSigText(sig)}
	}
	return out
}

// implementsIface: does a type's method set hold every method of the
// interface, by name and by signature text, or by name only when generic?
func implementsIface(concrete, iface map[string]methodEntry, gen bool) bool {
	for name, im := range iface {
		cm, ok := concrete[name]
		if !ok {
			return false
		}
		if !gen && cm.sigText != im.sigText {
			return false
		}
	}
	return true
}

// fullSigText is the comparison text of a signature: its shape, with no
// parameter or result names and full package paths, so two type objects of the
// same package compare equal and differently named parameters still match.
func fullSigText(sig *types.Signature) string {
	return namelessSigText(sig)
}
