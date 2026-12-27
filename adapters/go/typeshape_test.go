package main

import (
	"testing"
)

// TestRuleReflectReachesTypes: Go has no lookup of a function or a type by
// name. Reflection reaches only values the program already holds, and whoever
// makes a value names its type, so a type reaches all its methods (promoted
// ones of embedded types too) and the types of its fields, and reflect is no
// uncertain lookup any more.
func TestRuleReflectReachesTypes(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/reflect.go", `package price

// base carries a method promoted into Wrap.
type base struct{}

// Kind is reached only through reflection in the tests.
func (base) Kind() string { return "base" }

// Label names a line for logs.
func (i Item) Label() string { return "item:" + i.Name }

// Wrap embeds base and Item.
type Wrap struct {
	base
	Item
}

// Holder holds an Item in a field.
type Holder struct {
	Inner Item
}
`)
		write(t, dir, "price/reflect_test.go", `package price

import (
	"reflect"
	"testing"
)

func TestReflectMethod(t *testing.T) {
	w := reflect.ValueOf(Wrap{Item: Item{Name: "tea"}})
	if got := w.MethodByName("Kind").Call(nil); len(got) != 1 {
		t.Fatal("kind")
	}
	if got := w.MethodByName("Label").Call(nil); len(got) != 1 {
		t.Fatal("label")
	}
	h := reflect.ValueOf(Holder{Inner: Item{Name: "tea"}})
	if got := h.Field(0).MethodByName("Label").Call(nil); len(got) != 1 {
		t.Fatal("field label")
	}
}
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	tid := "test:go:shop-go/price.TestReflectMethod"
	if hasEdge(g, tid, "*", "names-at-run-time") {
		t.Errorf("reflect is still an uncertain lookup")
	}
	for _, id := range []string{
		"go:shop-go/price.Item.Label",
		"go:shop-go/price.base.Kind",
	} {
		if !testReaches(g, tid, id) {
			t.Errorf("%s does not reach %s through the type", tid, id)
		}
	}
	// a change of a method called only by reflection still selects the test
	got := reachAfterEditIn(t, setup, "price/reflect.go", `return "base"`, `return "b"`)
	if !got[tid] {
		t.Errorf("a change of a method reached only by reflect selects %v", keys(got))
	}
}
