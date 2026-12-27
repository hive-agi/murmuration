package main

import (
	"testing"
)

// TestRulePureExprShapes: the initializer purity of a package variable (R18):
// a map literal's keys are expressions and must be pure too; a composite
// literal under "&" is walked; a selector is pure only for a package-qualified
// name or a field of a non-pointer operand (S3).
func TestRulePureExprShapes(t *testing.T) {
	cases := []struct {
		name     string
		init     string
		deps     []string
		wantPure bool
	}{
		{
			name:     "map literal of pure keys and values",
			init:     `map[string]int{"a": 1, "b": 2}`,
			wantPure: true,
		},
		{
			name:     "map literal with a computed key is impure",
			init:     `map[string]int{compute(): 1}`,
			deps:     []string{"func compute() string { return \"k\" }"},
			wantPure: false,
		},
		{
			name:     "address of a composite literal with an element computed",
			init:     `&[]int{computeInt()}`,
			deps:     []string{"func computeInt() int { return 3 }"},
			wantPure: false,
		},
		{
			name:     "address of a composite literal of literals is pure",
			init:     `&[]int{1, 2}`,
			wantPure: true,
		},
		{
			name:     "package-qualified selector is pure",
			init:     `price.TaxBasisPoints`,
			wantPure: true,
		},
		{
			name:     "field selector on a non-pointer value is pure",
			init:     `defaultItem.Cents`,
			wantPure: true,
		},
		{
			name:     "field selector on a pointer operand is impure",
			init:     `defaultItemPtr.Cents`,
			wantPure: false,
		},
		{
			name:     "field selector on a call result is impure",
			init:     `computeItem().Cents`,
			deps:     []string{"func computeItem() Item { return Item{} }"},
			wantPure: false,
		},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			setup := func(dir string) {
				extra := ""
				for _, d := range c.deps {
					extra += "\n" + d + "\n"
				}
				write(t, dir, "cart/purevar.go", `package cart

import "shop-go/price"

type Item struct{ Cents int }

var defaultItem = Item{Cents: 1}
var defaultItemPtr = &Item{Cents: 2}

var Probe = `+c.init+`
`+extra)
			}
			dir := copyFixture(t)
			setup(dir)
			g := mustAnalyze(t, dir)
			linked := hasEdge(g, "go:shop-go/cart", "go:shop-go/cart.Probe", "uses")
			if c.wantPure && linked {
				t.Errorf("a pure initializer linked its package")
			}
			if !c.wantPure && !linked {
				t.Errorf("an impure initializer did not link its package")
			}
		})
	}
}
