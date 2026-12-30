package main

import (
	"strings"
	"testing"
)

// flowModule is readsModule with a vendored library that reads the file it is
// given, which the analyzer does not follow.
func flowModule(t *testing.T, imports, body string) string {
	t.Helper()
	dir := readsModule(t, imports+" example.com/lib", body)
	write(t, dir, "go.mod", "module made.up\n\ngo 1.23\n\nrequire example.com/lib v1.0.0\n")
	write(t, dir, "vendor/modules.txt", "# example.com/lib v1.0.0\n## explicit; go 1.23\nexample.com/lib\n")
	write(t, dir, "vendor/example.com/lib/lib.go", `package lib

import "os"

func Load(path string) string { b, _ := os.ReadFile(path); return string(b) }
`)
	return dir
}

// TestATextThatLeavesTheSight: a text that names a file comes back by a way the
// analyzer does not know, and a library reads the file.
func TestATextThatLeavesTheSight(t *testing.T) {
	for _, c := range []struct{ name, imports, body string }{
		{"a bare return", "", `
func golden() (path string) { path = "testdata/a.txt"; return }
func TestX(t *testing.T) { lib.Load(golden()) }
`},
		{"a bare return of two results", "", `
func golden() (path string, err error) { path = "testdata/a.txt"; return }
func TestX(t *testing.T) { path, _ := golden(); lib.Load(path) }
`},
		{"a bare return of a directory", "", `
func golden() (dir string) { dir = "testdata"; return }
func TestX(t *testing.T) { lib.Load(golden() + "/a.txt") }
`},
		{"a named result that a closure sets", "", `
func golden() (path string) { func() { path = "testdata/a.txt" }(); return }
func TestX(t *testing.T) { lib.Load(golden()) }
`},
		{"a named result of a closure", "", `
func TestX(t *testing.T) {
	golden := func() (path string) { path = "testdata/a.txt"; return }
	lib.Load(golden())
}
`},
		{"a named result of a method", "", `
type files struct{}
func (files) golden() (path string) { path = "testdata/a.txt"; return }
func TestX(t *testing.T) { lib.Load(files{}.golden()) }
`},
		{"the text of an error", "errors", `
func TestX(t *testing.T) { lib.Load(errors.New("testdata/a.txt").Error()) }
`},
		{"the text of a formatted error", "fmt", `
func TestX(t *testing.T) { lib.Load(fmt.Errorf("%s", "testdata/a.txt").Error()) }
`},
		{"a formatted error with the text in its format", "fmt", `
func TestX(t *testing.T) { lib.Load(fmt.Errorf("testdata/a.txt").Error()) }
`},
		{"the name of a subtest", "", `
func TestX(t *testing.T) {
	t.Run("testdata/a.txt", func(t *testing.T) { lib.Load(t.Name()[len("TestX/"):]) })
}
`},
		{"a panic", "", `
func TestX(t *testing.T) {
	defer func() { lib.Load(recover().(string)) }()
	panic("testdata/a.txt")
}
`},
		{"a logger with a writer", "bytes log", `
func TestX(t *testing.T) {
	var b bytes.Buffer
	log.New(&b, "", 0).Print("testdata/a.txt")
	lib.Load(b.String())
}
`},
		{"the logger of the process with a writer", "bytes log", `
func TestX(t *testing.T) {
	var b bytes.Buffer
	log.SetOutput(&b)
	log.Print("testdata/a.txt")
	lib.Load(b.String())
}
`},
		{"a value that a printer asks for its text", "", `
type golden string
func (g golden) String() string { return lib.Load(string(g)) }
func TestX(t *testing.T) { t.Log(golden("testdata/a.txt")) }
`},
		{"an error that a printer asks for its text", "", `
type golden string
func (g golden) Error() string { return lib.Load(string(g)) }
func TestX(t *testing.T) { t.Log(golden("testdata/a.txt")) }
`},
		{"a structure that a printer asks for its text", "", `
type golden struct{ path string }
func (g golden) String() string { return lib.Load(g.path) }
func TestX(t *testing.T) { t.Log(golden{"testdata/a.txt"}) }
`},
		{"a value that a formatter asks for its text", "fmt", `
type golden string
func (g golden) String() string { return lib.Load(string(g)) }
func TestX(t *testing.T) { if fmt.Sprint(golden("testdata/a.txt")) == "" { t.Fatal() } }
`},
		{"the characters of a text", "", `
func TestX(t *testing.T) {
	p := ""
	for _, c := range "testdata/a.txt" { p += string(c) }
	lib.Load(p)
}
`},
		{"one character after the other", "", `
func TestX(t *testing.T) {
	const s = "testdata/a.txt"
	var p []byte
	for i := 0; i < len(s); i++ { p = append(p, s[i]) }
	lib.Load(string(p))
}
`},
		{"a closure that gets the characters", "strings", `
func TestX(t *testing.T) {
	p := ""
	if strings.Map(func(c rune) rune { p += string(c); return -1 }, "testdata/a.txt") == "" { lib.Load(p) }
}
`},
		{"a closure that looks for a character", "strings", `
func TestX(t *testing.T) {
	p := ""
	if strings.IndexFunc("testdata/a.txt", func(c rune) bool { p += string(c); return false }) < 0 { lib.Load(p) }
}
`},
		{"the output of the process", "fmt io os", `
func TestX(t *testing.T) {
	r, w, _ := os.Pipe()
	os.Stdout = w
	fmt.Print("testdata/a.txt")
	w.Close()
	b, _ := io.ReadAll(r)
	lib.Load(string(b))
}
`},
		{"the error output of the process, through its address", "io os", `
func TestX(t *testing.T) {
	r, w, _ := os.Pipe()
	out := &os.Stderr
	*out = w
	print("testdata/a.txt")
	w.Close()
	b, _ := io.ReadAll(r)
	lib.Load(string(b))
}
`},
		{"a text that is compared", "os", `
func TestX(t *testing.T) { if os.Args[0] != "testdata/a.txt" { lib.Load(os.Args[0]) } }
`},
		{"a text in a case", "os", `
func TestX(t *testing.T) { switch p := os.Args[0]; p { case "testdata/a.txt": lib.Load(p) } }
`},
		{"a constant that repeats the one above it", "", `
const (
	first = "testdata/a.txt"
	second
)
func TestX(t *testing.T) { lib.Load(second) }
`},
		{"a constant in a function that repeats the one above it", "", `
func TestX(t *testing.T) {
	const (
		first = "testdata/a.txt"
		second
	)
	lib.Load(second)
}
`},
		{"a key that is not in a map", "", `
type key string
func TestX(t *testing.T) {
	defer func() { lib.Load(recover().(error).Error()) }()
	var none map[any]int
	none[key("testdata/a.txt")]++
}
`},
		{"a variable that a closure reads", "", `
func TestX(t *testing.T) {
	path := "testdata/a.txt"
	func() { lib.Load(path) }()
}
`},
		{"a variable whose address is taken", "", `
func TestX(t *testing.T) { path := "testdata/a.txt"; p := &path; lib.Load(*p) }
`},
		{"a parameter that is a named result of its caller", "", `
func same(path string) string { return path }
func golden() (path string) { path = same("testdata/a.txt"); return }
func TestX(t *testing.T) { lib.Load(golden()) }
`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, flowModule(t, c.imports, c.body))
			if got := filesReached(g, "TestX"); !strings.Contains(" "+strings.Join(got, " ")+" ", " * ") {
				t.Errorf("reads only %q", got)
			}
		})
	}
}

// TestReadersThatWereNotKnown: they open, move or cut the file they are given.
func TestReadersThatWereNotKnown(t *testing.T) {
	for _, c := range []struct{ name, imports, body string }{
		{"os.OpenInRoot", "os", `func TestX(t *testing.T) { _, _ = os.OpenInRoot("testdata", os.Args[0]) }`},
		{"os.Rename", "os", `func TestX(t *testing.T) { _ = os.Rename(os.Args[0], os.Args[1]) }`},
		{"os.Truncate", "os", `func TestX(t *testing.T) { _ = os.Truncate(os.Args[0], 0) }`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, "\n"+c.body+"\n"))
			if got := filesReached(g, "TestX"); len(got) == 0 || got[0] != "*" {
				t.Errorf("reads only %q", got)
			}
		})
	}
}

// TestNamesThatLeaveAScratchDirectory: only the standard library's own entry of
// a directory is sure to have a plain name.
func TestNamesThatLeaveAScratchDirectory(t *testing.T) {
	for _, c := range []struct{ name, imports, body string }{
		{"an entry that the module makes", "io/fs os path/filepath", `
type entry struct{ fs.DirEntry }
func (entry) Name() string { return os.Args[0] }
func TestX(t *testing.T) {
	var e fs.DirEntry = entry{}
	_, _ = os.ReadFile(filepath.Join(t.TempDir(), e.Name()))
}
`},
		{"an entry from a list that the module makes", "io/fs os path/filepath", `
type entry struct{ fs.DirEntry }
func (entry) Name() string { return os.Args[0] }
func TestX(t *testing.T) {
	for _, e := range []fs.DirEntry{entry{}} { _, _ = os.ReadFile(filepath.Join(t.TempDir(), e.Name())) }
}
`},
		{"a file information that the module makes", "io/fs os path/filepath", `
type info struct{ fs.FileInfo }
func (info) Name() string { return os.Args[0] }
func TestX(t *testing.T) { var i fs.FileInfo = info{}; _, _ = os.ReadFile(filepath.Join(t.TempDir(), i.Name())) }
`},
		{"a scratch directory as the second part of a name", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), t.TempDir())) }
`},
		{"a file in the module or in a scratch directory", "os", `
func TestX(t *testing.T) {
	dir := t.TempDir()
	if testing.Short() { dir = "testdata/a.txt" }
	_ = os.WriteFile(dir, nil, 0o600)
}
`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, c.body))
			if got := filesReached(g, "TestX"); len(got) == 0 || got[0] != "*" {
				t.Errorf("reads only %q", got)
			}
		})
	}
}

// TestATextThatStaysInSight: what the analyzer knows in full still costs nothing.
func TestATextThatStaysInSight(t *testing.T) {
	for _, c := range []struct{ name, imports, body string }{
		{"a message of the test", "", `
const path = "testdata/a.txt"
func TestX(t *testing.T) { t.Logf("see %s", path); t.Log(path); if len(path) == 0 { t.Fatal(path) } }
`},
		{"a message on the output", "fmt", `
func TestX(t *testing.T) { fmt.Println("testdata/a.txt") }
`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, c.body))
			if got := filesReached(g, "TestX"); len(got) != 0 {
				t.Errorf("reads %q\n%q", got, g.Uncertain)
			}
		})
	}
}
