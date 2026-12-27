package main

import (
	"testing"
)

// TestRuleChdirMoreCallsT2: chdirBinaries sees every call that changes the
// working directory of the process: os.Chdir, testing's Chdir, os.File.Chdir,
// syscall.Chdir, syscall.Fchdir and the same two of golang.org/x/sys/unix.
// A literal read in a binary whose package calls syscall.Chdir is uncertain.
func TestRuleChdirMoreCallsT2(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/chdir_syscall.go", `package report

import "syscall"

// ChdirTo changes the working directory of the process.
func ChdirTo(dir string) error { return syscall.Chdir(dir) }
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "*", "names-at-run-time") {
		t.Errorf("syscall.Chdir in a package of the binary did not make a literal read uncertain")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt", "reads-resource") {
		t.Errorf("a literal read kept its file edge in a binary that calls syscall.Chdir")
	}
	// a binary that does not hold report keeps its literal file edge
	if hasEdge(g, "test:go:shop-go/cart.TestTotal", "*", "names-at-run-time") {
		t.Errorf("syscall.Chdir in report made cart uncertain")
	}
}

// TestRuleChdirFchdirT2: syscall.Fchdir is a working-directory change too.
func TestRuleChdirFchdirT2(t *testing.T) {
	setup := func(dir string) {
		write(t, dir, "report/chdir_fd.go", `package report

import "syscall"

// ChdirFd changes the working directory of the process to an open directory.
func ChdirFd(fd int) error { return syscall.Fchdir(fd) }
`)
	}
	dir := copyFixture(t)
	setup(dir)
	g := mustAnalyze(t, dir)
	if !hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "*", "names-at-run-time") {
		t.Errorf("syscall.Fchdir in a package of the binary did not make a literal read uncertain")
	}
	if hasEdge(g, "test:go:shop-go/report_test.TestReceiptLiteral", "file:report/testdata/receipt.txt", "reads-resource") {
		t.Errorf("a literal read kept its file edge in a binary that calls syscall.Fchdir")
	}
}
