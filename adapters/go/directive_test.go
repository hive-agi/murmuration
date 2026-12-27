package main

import (
	"strings"
	"testing"
)

// TestRuleBlockLineDirectiveIsKept: isDirective keeps block-form line
// directives (/*line f:n*/), so changing one moves the package text (S9).
func TestRuleBlockLineDirectiveIsKept(t *testing.T) {
	setup := func(dir string, line string) {
		write(t, dir, "price/directive.go", "package price\n\n"+line+"\n\n// double returns twice x.\nfunc doublePrice(x int) int { return x * 2 }\n")
	}
	a := setupLine(t, "/*line gen.go:10*/")
	b := setupLine(t, "/*line gen.go:20*/")
	if subjectByID(t, a, "go:shop-go/price").Body == subjectByID(t, b, "go:shop-go/price").Body {
		t.Errorf("a block line directive was dropped from the package text")
	}
	if !strings.Contains(subjectByID(t, a, "go:shop-go/price").Body, "/*line gen.go:10*/") {
		t.Errorf("the block line directive is not in the package text: %q", subjectByID(t, a, "go:shop-go/price").Body)
	}
	// a plain block comment is still dropped
	c := setupLine(t, "/* ordinary comment */")
	if strings.Contains(subjectByID(t, c, "go:shop-go/price").Body, "ordinary comment") {
		t.Errorf("a plain block comment was kept in the package text")
	}
	_ = setup
}

func setupLine(t *testing.T, line string) *Graph {
	t.Helper()
	dir := copyFixture(t)
	write(t, dir, "price/directive.go", "package price\n\n"+line+"\n\n// double returns twice x.\nfunc doublePrice(x int) int { return x * 2 }\n")
	return mustAnalyze(t, dir)
}
