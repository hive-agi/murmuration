package main

import (
	"testing"
)

// TestRuleMoreUncertainReadersS7: archive/zip.OpenReader, debug/buildinfo.ReadFile,
// debug/elf.Open, debug/macho.Open, debug/pe.Open, debug/plan9obj.Open,
// net/http's ServeTLS family and golang.org/x/sys/unix make the owner an
// uncertain lookup, whatever the path (S7). The path is computed here, so no
// path-string rule of R8 can be what makes the owner uncertain.
func TestRuleMoreUncertainReadersS7(t *testing.T) {
	cases := []struct {
		name string
		src  string
		test string
	}{
		{"zip-open-reader", `package report_test

import (
	"archive/zip"
	"os"
	"testing"
)

func TestZipOpen(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := zip.OpenReader(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestZipOpen"},
		{"debug-buildinfo", `package report_test

import (
	"debug/buildinfo"
	"os"
	"testing"
)

func TestBuildinfo(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := buildinfo.ReadFile(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestBuildinfo"},
		{"debug-elf", `package report_test

import (
	"debug/elf"
	"os"
	"testing"
)

func TestElf(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := elf.Open(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestElf"},
		{"debug-macho", `package report_test

import (
	"debug/macho"
	"os"
	"testing"
)

func TestMacho(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := macho.Open(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestMacho"},
		{"debug-pe", `package report_test

import (
	"debug/pe"
	"os"
	"testing"
)

func TestPe(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := pe.Open(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestPe"},
		{"debug-plan9obj", `package report_test

import (
	"debug/plan9obj"
	"os"
	"testing"
)

func TestPlan9obj(t *testing.T) {
	name := os.Getenv("S7_FILE")
	if _, err := plan9obj.Open(name); err != nil {
		t.Fatal(err)
	}
}
`, "test:go:shop-go/report_test.TestPlan9obj"},
		{"http-listen-tls", `package report_test

import (
	"net/http"
	"os"
	"testing"
)

func TestListenTLS(t *testing.T) {
	file := os.Getenv("S7_FILE")
	srv := &http.Server{}
	_ = srv.ListenAndServeTLS(file, file)
	_ = srv.ServeTLS(nil, file, file)
	_ = http.ListenAndServeTLS(":0", file, file, nil)
	_ = http.ServeTLS(nil, nil, file, file)
}
`, "test:go:shop-go/report_test.TestListenTLS"},
	}
	for _, c := range cases {
		c := c
		t.Run(c.name, func(t *testing.T) {
			dir := copyFixture(t)
			write(t, dir, "report/s7_"+c.name+"_test.go", c.src)
			g := mustAnalyze(t, dir)
			if !testReaches(g, c.test, "*") {
				t.Errorf("%s: %s does not reach *", c.name, c.test)
			}
		})
	}
}

// TestRuleSysoFileMakesThePackageUncertain: a package with a .syso file is
// uncertain like one with assembly (S7).
func TestRuleSysoFileMakesThePackageUncertain(t *testing.T) {
	dir := copyFixture(t)
	write(t, dir, "price/resource.syso", "\x00\x01\x02")
	g := mustAnalyzeBroken(t, dir) // no object file for go
	if !hasEdge(g, "go:shop-go/price", "*", "names-at-run-time") {
		t.Errorf("a package with a .syso file is not uncertain")
	}
	if !hasEdge(g, "go:shop-go/price.WithTax", "*", "names-at-run-time") {
		t.Errorf("a subject of a package with a .syso file is not uncertain")
	}
}
