package main

import (
	"testing"
)

// TestRulePathLiteralArgumentPositionQ9: by argument position these arguments
// of strings and of bytes can never be a path, whatever the call returns: the
// separator of Split, SplitN, SplitAfter, SplitAfterN, SplitSeq,
// SplitAfterSeq, Join and Cut; the cutset of Trim, TrimLeft, TrimRight; the
// prefix or suffix of TrimPrefix, TrimSuffix, CutPrefix, CutSuffix; the old
// text of Replace and ReplaceAll. The new text of Replace and ReplaceAll, the
// elements of Join, the first argument of all of them and every argument of
// fmt keep the T3 rule: they are paths where the result goes on to other code.
func TestRulePathLiteralArgumentPositionQ9(t *testing.T) {
	cases := []struct {
		name string
		body string
		want bool // whether the test must reach "*"
	}{
		{"splitSeparator", `if len(strings.Split("a.b", ".")) != 2 { t.Fatal("split") }`, false},
		{"splitNSeparator", `if len(strings.SplitN("a.b", ".", 2)) != 2 { t.Fatal("splitn") }`, false},
		{"splitAfterSeparator", `if len(strings.SplitAfter("a.b", ".")) != 2 { t.Fatal("after") }`, false},
		{"splitAfterNSeparator", `if len(strings.SplitAfterN("a.b", ".", 2)) != 2 { t.Fatal("aftern") }`, false},
		{"splitSeqSeparator", `n := 0; for range strings.SplitSeq("a.b", ".") { n++ }; if n != 2 { t.Fatal("seq") }`, false},
		{"splitAfterSeqSeparator", `n := 0; for range strings.SplitAfterSeq("a.b", ".") { n++ }; if n != 2 { t.Fatal("seq2") }`, false},
		{"joinSeparator", `if strings.Join([]string{"a", "b"}, ".") != "a.b" { t.Fatal("join") }`, false},
		{"cutSeparator", `if _, _, ok := strings.Cut("a.b", "."); !ok { t.Fatal("cut") }`, false},
		{"trimCutset", `if strings.Trim("a.b", ".") != "a.b" { t.Fatal("trim") }`, false},
		{"trimLeftCutset", `if strings.TrimLeft("a.b", ".") != "a.b" { t.Fatal("trimleft") }`, false},
		{"trimRightCutset", `if strings.TrimRight("a.b", ".") != "a.b" { t.Fatal("trimright") }`, false},
		{"trimPrefixPrefix", `if strings.TrimPrefix("a.b", ".") != "a.b" { t.Fatal("prefix") }`, false},
		{"trimSuffixSuffix", `if strings.TrimSuffix("a.b", ".") != "a.b" { t.Fatal("suffix") }`, false},
		{"cutPrefixPrefix", `if _, ok := strings.CutPrefix("a.b", "."); ok { t.Fatal("cutprefix") }`, false},
		{"cutSuffixSuffix", `if _, ok := strings.CutSuffix("a.b", "."); ok { t.Fatal("cutsuffix") }`, false},
		{"replaceOldText", `if strings.Replace("x/a", "testdata/page.tmpl", "y", 1) == "" { t.Fatal("replace") }`, false},
		{"replaceAllOldText", `if strings.ReplaceAll("x/a", "testdata/page.tmpl", "y") == "" { t.Fatal("replaceall") }`, false},
		{"replaceNewTextStaysPath", `hand(strings.ReplaceAll("x/a", "a", "testdata/page.tmpl"))`, true},
		{"joinElementStaysPath", `hand(strings.Join([]string{"testdata/page.tmpl", "b"}, "."))`, true},
		{"splitFirstArgStaysPath", `hand(strings.Split("testdata/page.tmpl", ".")[0])`, true},
		{"splitThenEach", `for _, s := range strings.Split("testdata/page.tmpl", ".") { hand(s) }`, true},
		{"trimSpaceStillPath", `hand(strings.TrimSpace("testdata/page.tmpl"))`, true},
		{"fmtSprintStillPath", `hand(fmt.Sprint("."))`, true},
		{"fmtSprintfStillPath", `hand(fmt.Sprintf("%s", "testdata/page.tmpl"))`, true},
		{"cutStillPath", `s, _, _ := strings.Cut("testdata/page.tmpl", "."); hand(s)`, true},
		{"builderStillPath", `var b strings.Builder; b.WriteString("testdata/page.tmpl"); hand(b.String())`, true},
		{"trimSpaceCompared", `if strings.TrimSpace("testdata/page.tmpl") == "" { t.Fatal("space") }`, false},
		{"splitCounted", `if len(strings.Split("testdata/page.tmpl", ".")) != 2 { t.Fatal("first") }`, false},
		{"bytesSplitSeparator", `if len(bytes.Split([]byte("a.b"), []byte("."))) != 2 { t.Fatal("bsplit") }`, false},
		{"bytesJoinSeparator", `if string(bytes.Join(bytes.Split([]byte("a.b"), []byte(".")), []byte("."))) == "" { t.Fatal("bjoin") }`, false},
		{"bytesTrimCutset", `if string(bytes.Trim([]byte("a.b"), ".")) == "" { t.Fatal("btrim") }`, false},
		{"bytesTrimPrefix", `if string(bytes.TrimPrefix([]byte("a.b"), []byte("."))) == "" { t.Fatal("bprefix") }`, false},
		{"bytesReplaceOldText", `if string(bytes.ReplaceAll([]byte("x/a"), []byte("testdata/page.tmpl"), []byte("y"))) == "" { t.Fatal("breplace") }`, false},
		{"bytesReplaceNewTextStaysPath", `hand(string(bytes.ReplaceAll([]byte("x/a"), []byte("a"), []byte("testdata/page.tmpl"))))`, true},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			setup := func(dir string) {
				write(t, dir, "report/testdata/page.tmpl", "page template\n")
				write(t, dir, "report/argpos_test.go", `package report_test

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"testing"
)

// hand gives the text to code that the module does not hold.
func hand(s string) { _ = os.Setenv("FIXTURE", s) }

var _ = json.Marshal
var _ = fmt.Sprint
var _ = bytes.Split
var _ = strings.Split

func TestArgPos(t *testing.T) {
	`+c.body+`
}
`)
			}
			dir := copyFixture(t)
			setup(dir)
			g := mustAnalyze(t, dir)
			id := "test:go:shop-go/report_test.TestArgPos"
			got := testReaches(g, id, "*")
			if got != c.want {
				t.Errorf("%s: reach * = %v, want %v", c.name, got, c.want)
			}
		})
	}
}
