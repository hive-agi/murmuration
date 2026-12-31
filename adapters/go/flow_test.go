package main

import "testing"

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

// compiles fails a case whose module does not type-check: every test of such a
// package runs on every change, whatever the case is about.
func compiles(t *testing.T, g *Graph) {
	t.Helper()
	for id, whys := range g.Uncertain {
		for _, why := range whys {
			if why == "the package does not type-check" {
				t.Fatalf("%s: %s", id, why)
			}
		}
	}
}

func reaches(files []string, want string) bool {
	for _, f := range files {
		if f == want {
			return true
		}
	}
	return false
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
		{"the output of the process, through its address", "fmt io os", `
func TestX(t *testing.T) {
	r, w, _ := os.Pipe()
	out := &os.Stdout
	*out = w
	fmt.Print("testdata/a.txt")
	w.Close()
	b, _ := io.ReadAll(r)
	lib.Load(string(b))
}
`},
		{"the output of the process, which a library may read", "fmt", `
func TestX(t *testing.T) { fmt.Print("testdata/a.txt"); lib.Load("") }
`},
		{"the characters of a text as a list", "bytes", `
func TestX(t *testing.T) { lib.Load(string(bytes.Runes([]byte("testdata/a.txt")))) }
`},
		{"a named result that a deferred closure reads", "", `
func golden() (path string) { defer func() { lib.Load(path) }(); return "testdata/a.txt" }
func TestX(t *testing.T) { golden() }
`},
		{"the report of the tests, which TestMain reads", "io os", `
func TestMain(m *testing.M) {
	r, w, _ := os.Pipe()
	os.Stdout = w
	m.Run()
	w.Close()
	b, _ := io.ReadAll(r)
	lib.Load(string(b))
}
func TestX(t *testing.T) { t.Log("testdata/a.txt") }
`},
		{"a character that is a new key", "", `
func TestX(t *testing.T) {
	seen := map[rune]bool{}
	for _, c := range "testdata/a.txt" { seen[c] = true }
	p := ""
	for c := range seen { p += string(c) }
	lib.Load(p)
}
`},
		{"a test of the module's own that keeps its messages", "fmt", `
type keeper struct { testing.TB; said string }
func (k *keeper) Log(args ...any) { k.said += fmt.Sprint(args...) }
func say(t testing.TB) { t.Log("testdata/a.txt") }
func TestX(t *testing.T) { k := &keeper{TB: t}; say(k); lib.Load(k.said) }
`},
		{"structures that are compared", "", `
type golden struct{ path string }
func same(g golden) bool { if g == (golden{"testdata/a.txt"}) { lib.Load(g.path); return true }; return false }
func TestX(t *testing.T) { same(golden{}) }
`},
		{"a character that is changed and changed back", "unicode", `
func TestX(t *testing.T) {
	p := ""
	for _, c := range "testdata/a.txt" { p += string(unicode.ToLower(c)) }
	lib.Load(p)
}
`},
		{"a character in a sum of numbers", "", `
func TestX(t *testing.T) {
	p := ""
	for _, c := range "testdata/a.txt" { p += string(c - 0) }
	lib.Load(p)
}
`},
		{"a reader of a text that gets another text", "io strings", `
func TestX(t *testing.T) {
	r := strings.NewReader("")
	r.Reset("testdata/a.txt")
	b, _ := io.ReadAll(r)
	lib.Load(string(b))
}
`},
		{"the name of a source whose text is given", "go/parser go/token", `
func TestX(t *testing.T) {
	set := token.NewFileSet()
	f, _ := parser.ParseFile(set, "testdata/a.txt", "package x", 0)
	lib.Load(set.Position(f.Pos()).Filename)
}
`},
		{"a text that is compared", "os", `
func TestX(t *testing.T) { if os.Args[0] != "testdata/a.txt" { lib.Load(os.Args[0]) } }
`},
		{"a result that is compared", "os", `
func TestX(t *testing.T) { if os.Getenv("P") == "testdata/a.txt" { lib.Load(os.Getenv("P")) } }
`},
		{"a text that a function compares", "os strings", `
func TestX(t *testing.T) { if p := os.Args[0]; strings.EqualFold(p, "testdata/a.txt") { lib.Load(p) } }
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
		{"a directory of a named type", "", `
type dir string
func TestX(t *testing.T) { d := dir("testdata"); lib.Load(string(d) + "/a.txt") }
`},
		{"a constant directory of a named type", "", `
type dir string
const where dir = "testdata"
func TestX(t *testing.T) { lib.Load(string(where) + "/a.txt") }
`},
		{"a directory that is a parameter of a named type", "", `
type dir string
func load(d dir) { lib.Load(string(d) + "/a.txt") }
func TestX(t *testing.T) { load("testdata") }
`},
		{"a directory in a field of a named type", "", `
type dir string
type golden struct{ in dir }
func TestX(t *testing.T) { g := golden{in: "testdata"}; lib.Load(string(g.in) + "/a.txt") }
`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, flowModule(t, c.imports, c.body))
			compiles(t, g)
			if got := filesReached(g, "TestX"); !reaches(got, "*") && !reaches(got, fileA) {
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
		{"os.Chmod", "os", `func TestX(t *testing.T) { _ = os.Chmod(os.Args[0], 0o600) }`},
		{"os.Truncate", "os", `func TestX(t *testing.T) { _ = os.Truncate(os.Args[0], 0) }`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, "\n"+c.body+"\n"))
			compiles(t, g)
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
		{"a test of the module's own with a directory of its own", "os path/filepath", `
type inside struct{ testing.TB }
func (inside) TempDir() string { return "testdata" }
func read(t testing.TB) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), "a.txt")) }
func TestX(t *testing.T) { read(inside{t}) }
`},
		{"an entry of a walk, which can be the way up", "io/fs os path/filepath", `
func TestX(t *testing.T) {
	_ = filepath.WalkDir("..", func(_ string, d fs.DirEntry, _ error) error { _, _ = os.ReadFile(filepath.Join(t.TempDir(), d.Name())); return nil })
}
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
			compiles(t, g)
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
		{"a message of a helper for all tests", "", `
func say(t testing.TB) { t.Helper(); t.Log("testdata/a.txt") }
func TestX(t *testing.T) { say(t) }
`},
		{"a key of a named type that has the name of a directory", "", `
type target string
const golden target = "testdata"
var known = map[target]int{}
func cost(of target) int { switch of { case golden: return 1 }; return known[of] }
func TestX(t *testing.T) { if cost(golden) != 1 { t.Fatal(golden) } }
`},
		{"a file that is cut by its handle", "os path/filepath", `
func TestX(t *testing.T) { f, _ := os.Create(filepath.Join(t.TempDir(), "x")); _ = f.Truncate(int64(len(os.Args))) }
`},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, c.body))
			compiles(t, g)
			if got := filesReached(g, "TestX"); len(got) != 0 {
				t.Errorf("reads %q\n%q", got, g.Uncertain)
			}
		})
	}
}
