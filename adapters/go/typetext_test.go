package main

import (
	"strings"
	"testing"
)

// TestRuleTypeTextHasTypeParameters: a named generic type keeps its type
// parameters with their constraints in its interface text, and so does a
// generic function's signature, so `type Box[T any]` and `type Box[T comparable]`
// do not have the same text (S4).
func TestRuleTypeTextHasTypeParameters(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "price/box.go", `package price

// BoxA accepts any element.
type BoxA[T any] struct{ V T }

// BoxB accepts only comparable elements.
type BoxB[T comparable] struct{ V T }

// First is a generic function over any.
func First[T any](xs []T) (T, bool) {
	var zero T
	if len(xs) == 0 {
		return zero, false
	}
	return xs[0], true
}

// FirstComparable is the same shape over comparable.
func FirstComparable[T comparable](xs []T) (T, bool) {
	var zero T
	if len(xs) == 0 {
		return zero, false
	}
	return xs[0], true
}

// Getter returns the boxed value.
func (b BoxA[T]) Getter() T { return b.V }
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	a := subjectByID(t, g, "go:shop-go/price.BoxA")
	b := subjectByID(t, g, "go:shop-go/price.BoxB")
	if !strings.Contains(a.Interface, "[T any]") {
		t.Errorf("BoxA interface text lacks its type parameter and constraint: %q", a.Interface)
	}
	if !strings.Contains(b.Interface, "[T comparable]") {
		t.Errorf("BoxB interface text lacks its type parameter and constraint: %q", b.Interface)
	}
	if a.Interface == b.Interface {
		t.Errorf("BoxA and BoxB have the same interface text: %q", a.Interface)
	}
	f := subjectByID(t, g, "go:shop-go/price.First")
	g2 := subjectByID(t, g, "go:shop-go/price.FirstComparable")
	if !strings.Contains(f.Interface, "[T any]") {
		t.Errorf("First signature text lacks its type parameter: %q", f.Interface)
	}
	if !strings.Contains(g2.Interface, "[T comparable]") {
		t.Errorf("FirstComparable signature text lacks its type parameter: %q", g2.Interface)
	}
	if f.Interface == g2.Interface {
		t.Errorf("generic First and FirstComparable have the same signature text: %q", f.Interface)
	}
	m := subjectByID(t, g, "go:shop-go/price.BoxA.Getter")
	if !strings.Contains(m.Interface, "[T any]") {
		t.Errorf("generic method signature text lacks its type parameter: %q", m.Interface)
	}
}
