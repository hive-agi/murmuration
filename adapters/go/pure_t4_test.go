package main

import (
	"testing"
)

// TestRulePureInitPanicsT4: a variable whose initialiser can panic at start-up
// is not pure, so the package does have an edge to it. A map key is pure only
// when its type is comparable and holds no interface anywhere; a field selector
// is pure only when types.Selection.Indirect() is false.
func TestRulePureInitPanicsT4(t *testing.T) {
	cases := []struct {
		name     string
		decls    string
		init     string
		wantPure bool
	}{
		{
			name:     "map key type holds an interface",
			decls:    "func f() {}\n",
			init:     `map[any]int{[1]any{f}: 1}`,
			wantPure: false,
		},
		{
			name:     "map key type of plain comparable scalars",
			decls:    "\n",
			init:     `map[[2]int]string{[2]int{1, 2}: "a"}`,
			wantPure: true,
		},
		{
			name:     "promoted field through an embedded pointer",
			decls:    "type Inner struct{ X int }\ntype Emb struct{ *Inner }\n",
			init:     `Emb{}.X`,
			wantPure: false,
		},
		{
			name:     "own field of a non-pointer struct",
			decls:    "type Inner struct{ X int }\ntype Emb struct{ Inner }\n",
			init:     `Emb{}.X`,
			wantPure: true,
		},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			setup := func(dir string) {
				write(t, dir, "cart/pure4.go", `package cart

`+c.decls+`

var Probe = `+c.init+`
`)
			}
			dir := copyFixture(t)
			setup(dir)
			g := mustAnalyze(t, dir)
			linked := hasEdge(g, "go:shop-go/cart", "go:shop-go/cart.Probe", "uses")
			if c.wantPure && linked {
				t.Errorf("a pure initializer linked its package")
			}
			if !c.wantPure && !linked {
				t.Errorf("an initializer that can panic did not link its package")
			}
		})
	}
}
