package main

import (
	"sort"
	"strings"
	"testing"
)

// readsModule is a module of one package `reads` whose test file has `body`
// below its imports, with the files that body may name.
func readsModule(t *testing.T, imports, body string) string {
	t.Helper()
	dir := t.TempDir()
	write(t, dir, "go.mod", "module made.up\n\ngo 1.23\n")
	write(t, dir, "docs/cases/one.json", "1\n")
	write(t, dir, "docs/cases/two.json", "2\n")
	write(t, dir, "docs/laws.edn", "{}\n")
	write(t, dir, "deep/reads/reads.go", "package reads\n")
	write(t, dir, "deep/reads/testdata/a.txt", "a\n")
	write(t, dir, "deep/reads/testdata/b.txt", "b\n")
	write(t, dir, "deep/reads/testdata/sub/c.txt", "c\n")
	write(t, dir, "helper/helper.go", `package helper

import (
	"os"
	"path/filepath"
)

// Golden is called from test files: the directory is that of the caller.
func Golden(name string) ([]byte, error) {
	return os.ReadFile(filepath.Join("testdata", name))
}
`)
	source := "package reads\n\nimport (\n"
	for _, imp := range strings.Fields("testing " + imports) {
		source += "\t\"" + imp + "\"\n"
	}
	write(t, dir, "deep/reads/reads_test.go", source+")\n"+body)
	return dir
}

// filesReached are the files, not the directories, that a test of the package
// `reads` depends on, and "*" when it runs on every change.
func filesReached(g *Graph, test string) []string {
	next := map[string][]string{}
	for _, e := range g.Edges {
		next[e.From] = append(next[e.From], e.To)
	}
	start := "test:go:made.up/deep/reads." + test
	seen := map[string]bool{start: true}
	queue := []string{start}
	var found []string
	for len(queue) > 0 {
		id := queue[0]
		queue = queue[1:]
		if id == "*" {
			found = append(found, id)
		} else if strings.HasPrefix(id, "file:") && !strings.HasSuffix(id, "/") {
			found = append(found, strings.TrimPrefix(id, "file:"))
		}
		for _, to := range next[id] {
			if !seen[to] {
				seen[to] = true
				queue = append(queue, to)
			}
		}
	}
	sort.Strings(found)
	return found
}

const (
	fileA = "deep/reads/testdata/a.txt"
	fileB = "deep/reads/testdata/b.txt"
	fileC = "deep/reads/testdata/sub/c.txt"
	one   = "docs/cases/one.json"
	two   = "docs/cases/two.json"
	laws  = "docs/laws.edn"
)

// TestPathsThatTheSourceBounds: a path that is put together from constants
// names its files, whatever form the source gives it.
func TestPathsThatTheSourceBounds(t *testing.T) {
	for _, c := range []struct {
		name, imports, body string
		want                map[string][]string
	}{
		{"joined constants", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join("testdata", "a.txt")) }
func TestUp(t *testing.T) { _, _ = os.ReadFile(filepath.Join("..", "..", "docs", "cases", "one.json")) }
`, map[string][]string{"TestX": {fileA}, "TestUp": {one}}},

		{"a constant and a sum", "os", `
const dir = "testdata/"
const contract = "../../docs/laws.edn"
func TestX(t *testing.T) { _, _ = os.ReadFile(dir + "a.txt") }
func TestContract(t *testing.T) {
	if _, err := os.ReadFile(contract); err != nil { t.Fatalf("read %s: %v", contract, err) }
}
`, map[string][]string{"TestX": {fileA}, "TestContract": {laws}}},

		{"a variable, with every value it is given", "os path/filepath", `
func TestX(t *testing.T) {
	path := filepath.Join("testdata", "a.txt")
	if testing.Short() { path = filepath.Join("testdata", "b.txt") }
	_, _ = os.ReadFile(path)
}
func TestY(t *testing.T) {
	root := filepath.Join("..", "..")
	var cases = filepath.Join(root, "docs", "cases")
	_, _ = os.Open(filepath.Join(cases, "two.json"))
}
`, map[string][]string{"TestX": {fileA, fileB}, "TestY": {two}}},

		{"a helper reads what each caller names", "os path/filepath", `
func load(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile("testdata/" + name)
	if err != nil { t.Fatalf("fixture %s: %v", name, err) }
	return b
}
func deeper(t *testing.T, dir, name string) []byte { return load(t, filepath.Join(dir, name)) }
func TestX(t *testing.T) { load(t, "a.txt") }
func TestY(t *testing.T) { load(t, "b.txt") }
func TestZ(t *testing.T) { deeper(t, "sub", "c.txt") }
`, map[string][]string{"TestX": {fileA}, "TestY": {fileB}, "TestZ": {fileC}}},

		{"a helper of another package reads beside its caller", "made.up/helper", `
func TestX(t *testing.T) { _, _ = helper.Golden("a.txt") }
`, map[string][]string{"TestX": {fileA}}},

		{"a function that answers a path", "os path/filepath", `
func root() string { return filepath.Join("..", "..") }
func doc(name string) string { return filepath.Join(root(), "docs", name) }
func TestX(t *testing.T) { _, _ = os.ReadFile(doc("laws.edn")) }
`, map[string][]string{"TestX": {laws}}},

		{"each name of a list", "os path/filepath", `
func TestX(t *testing.T) {
	for _, name := range []string{"a.txt", "b.txt"} {
		t.Run(name, func(t *testing.T) { _, _ = os.ReadFile(filepath.Join("testdata", name)) })
	}
}
`, map[string][]string{"TestX": {fileA, fileB}}},

		{"a field of each case", "os path/filepath", `
func TestX(t *testing.T) {
	cases := []struct{ name, file string }{{"first", "a.txt"}, {name: "second", file: "b.txt"}}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) { _, _ = os.ReadFile(filepath.Join("testdata", c.file)) })
	}
}
`, map[string][]string{"TestX": {fileA, fileB}}},

		{"a directory of the run itself", "os path/filepath", `
func scratch(t *testing.T) string {
	dir, err := os.MkdirTemp("", "made-up")
	if err != nil { t.Fatal(err) }
	return dir
}
func TestX(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "a.txt"), nil, 0o600)
	_, _ = os.ReadFile(filepath.Join(dir, "a.txt"))
	_, _ = os.ReadDir(dir)
}
func TestY(t *testing.T) {
	dir, err := os.MkdirTemp("", "x")
	if err != nil { t.Fatal(err) }
	defer os.RemoveAll(dir)
	_, _ = os.Stat(filepath.Join(dir, t.Name()))
}
func TestZ(t *testing.T) { _ = os.RemoveAll(scratch(t)) }
`, map[string][]string{"TestX": nil, "TestY": nil, "TestZ": nil}},

		{"directories", "os path/filepath io/fs", `
func TestList(t *testing.T) { _, _ = os.ReadDir(filepath.Join("..", "..", "docs", "cases")) }
func TestWalk(t *testing.T) {
	_ = filepath.WalkDir(filepath.Join("testdata", "sub"), func(string, fs.DirEntry, error) error { return nil })
}
func TestGlob(t *testing.T) { _, _ = filepath.Glob("testdata/s*/*.txt") }
func TestOpen(t *testing.T) { _, _ = os.Open("testdata/sub") }
`, map[string][]string{"TestList": {one, two}, "TestWalk": {fileC}, "TestGlob": {fileA, fileB, fileC}, "TestOpen": {fileC}}},

		{"a file of Go that is parsed", "go/parser go/token path/filepath", `
func TestX(t *testing.T) {
	_, _ = parser.ParseFile(token.NewFileSet(), filepath.Join("..", "..", "helper", "helper.go"), nil, parser.SkipObjectResolution)
}
func TestText(t *testing.T) { _, _ = parser.ParseFile(token.NewFileSet(), "made-up.go", "package x", 0) }
`, map[string][]string{"TestX": {"helper/helper.go"}, "TestText": nil}},

		{"an element of a list, an array and a map", "os", `
func TestList(t *testing.T) { names := []string{"a.txt", "b.txt"}; _, _ = os.ReadFile("testdata/" + names[len(os.Args)%2]) }
func TestArray(t *testing.T) { _, _ = os.ReadFile([2]string{"testdata/a.txt"}[len(os.Args)%2]) }
func TestField(t *testing.T) {
	cases := []struct{ file string }{{"testdata/a.txt"}, {"testdata/b.txt"}}
	for i := range cases { _, _ = os.ReadFile(cases[i].file) }
}
func TestMap(t *testing.T) {
	files := map[string]string{"x": "testdata/a.txt", "y": "testdata/b.txt"}
	_, _ = os.ReadFile(files[os.Args[0]])
}
func TestFound(t *testing.T) {
	files := map[string]string{"x": "testdata/a.txt"}
	if path, ok := files[os.Args[0]]; ok { _, _ = os.ReadFile(path) }
}
`, map[string][]string{"TestList": {fileA, fileB}, "TestArray": {fileA}, "TestField": {fileA, fileB},
			"TestMap": {fileA, fileB}, "TestFound": {fileA}}},

		{"an element that is not there is the empty text", "os", `
func TestMap(t *testing.T) { _, _ = os.ReadDir("testdata/" + map[string]string{"x": "sub"}[os.Args[0]]) }
func TestList(t *testing.T) { _, _ = os.ReadDir("testdata/" + []string{1: "sub"}[len(os.Args)%2]) }
func TestField(t *testing.T) { _, _ = os.ReadDir("testdata/" + [2]struct{ dir string }{{"sub"}}[len(os.Args)%2].dir) }
`, map[string][]string{"TestMap": {fileA, fileB, fileC}, "TestList": {fileA, fileB, fileC}, "TestField": {fileA, fileB, fileC}}},

		{"an absolute path", "os path/filepath", `
func TestX(t *testing.T) {
	root, err := filepath.Abs(filepath.Join("..", ".."))
	if err != nil { t.Fatal(err) }
	_, _ = os.ReadFile(filepath.Join(root, "docs", "laws.edn"))
	_, _ = os.ReadFile(root + "/docs/cases/one.json")
}
func TestAbove(t *testing.T) {
	here, _ := filepath.Abs(".")
	_, _ = os.ReadFile(filepath.Join(filepath.Dir(filepath.Dir(here)), "docs", "laws.edn"))
}
func TestHere(t *testing.T) { here, _ := filepath.Abs(""); _, _ = os.ReadDir(filepath.Join(here, "testdata", "sub")) }
`, map[string][]string{"TestX": {one, laws}, "TestAbove": {laws}, "TestHere": {fileC}}},

		{"a file that is written in a directory of the run", "os path/filepath", `
func put(t *testing.T, dir, name string) { _ = os.WriteFile(filepath.Join(dir, name), nil, 0o600) }
func TestX(t *testing.T) { put(t, t.TempDir(), "testdata") }
func TestY(t *testing.T) { _ = os.MkdirAll(filepath.Join(t.TempDir(), "testdata", "sub"), 0o700) }
`, map[string][]string{"TestX": nil, "TestY": nil}},

		{"a computed name that stays in a directory of the run", "fmt os path/filepath strconv", `
func TestNumber(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), "n" + strconv.Itoa(len(os.Args)) + ".txt")) }
func TestFormat(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), fmt.Sprintf("sub/%03d.txt", len(os.Args)))) }
func TestName(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), t.Name() + ".txt")) }
func TestEntries(t *testing.T) {
	dir := t.TempDir()
	entries, _ := os.ReadDir(dir)
	for _, e := range entries { _, _ = os.ReadFile(filepath.Join(dir, e.Name())) }
}
`, map[string][]string{"TestNumber": nil, "TestFormat": nil, "TestName": nil, "TestEntries": nil}},

		{"a key that is only looked up", "", `
func TestX(t *testing.T) { known := map[string]int{}; _ = known["testdata/a.txt"] }
`, map[string][]string{"TestX": nil}},
	} {
		t.Run(c.name, func(t *testing.T) {
			g := mustAnalyze(t, readsModule(t, c.imports, c.body))
			for test, want := range c.want {
				if got := filesReached(g, test); strings.Join(got, " ") != strings.Join(want, " ") {
					t.Errorf("%s reads %q, want %q\n%q", test, got, want, g.Uncertain)
				}
			}
		})
	}
}

// TestPathsThatTheSourceDoesNotBound: where a value may come from somewhere
// else, the test runs on every change.
func TestPathsThatTheSourceDoesNotBound(t *testing.T) {
	for _, c := range []struct{ name, imports, body string }{
		{"a caller with a computed name", "os strings", `
func load(name string) { _, _ = os.ReadFile("testdata/" + name) }
func TestX(t *testing.T) { load(strings.ToLower(os.Args[0])) }
`},
		{"a helper used as a value", "os", `
func load(name string) { _, _ = os.ReadFile("testdata/" + name) }
func TestX(t *testing.T) { f := load; f(os.Args[0]) }
`},
		{"a helper that calls itself", "os", `
func load(name string) { _, _ = os.ReadFile(name); load(name + "x") }
func TestX(t *testing.T) { load("testdata/a.txt") }
`},
		{"a parameter that is given another value", "os", `
func load(name string) { name = os.Args[0]; _, _ = os.ReadFile(name) }
func TestX(t *testing.T) { load("testdata/a.txt") }
`},
		{"a variable that grows", "os", `
func TestX(t *testing.T) { p := "testdata/"; p += os.Args[0]; _, _ = os.ReadFile(p) }
`},
		{"a variable whose address is taken", "os flag", `
func TestX(t *testing.T) { p := "testdata/a.txt"; flag.StringVar(&p, "p", p, ""); _, _ = os.ReadFile(p) }
`},
		{"a variable set by a closure", "os", `
func TestX(t *testing.T) {
	p := "testdata/a.txt"
	func() { p = os.Args[0] }()
	_, _ = os.ReadFile(p)
}
`},
		{"a list that is changed", "os", `
func TestX(t *testing.T) {
	names := []string{"testdata/a.txt"}
	names[0] = os.Args[0]
	for _, name := range names { _, _ = os.ReadFile(name) }
}
`},
		{"a list that is handed on", "os sort", `
func fill(names []string) { names[0] = os.Args[0] }
func TestX(t *testing.T) {
	names := []string{"testdata/a.txt"}
	fill(names)
	sort.Strings(names)
	for _, name := range names { _, _ = os.ReadFile(name) }
}
`},
		{"a case that is changed", "os", `
func TestX(t *testing.T) {
	cases := []struct{ file string }{{"testdata/a.txt"}}
	cases[0].file = os.Args[0]
	for _, c := range cases { _, _ = os.ReadFile(c.file) }
}
`},
		{"a field of the loop variable that is changed", "os", `
func TestX(t *testing.T) {
	for _, c := range []struct{ file string }{{"testdata/a.txt"}} { c.file = os.Args[0]; _, _ = os.ReadFile(c.file) }
}
`},
		{"a case that is computed", "os", `
func TestX(t *testing.T) {
	for _, c := range []struct{ file string }{{"testdata/a.txt"}, {os.Args[0]}} { _, _ = os.ReadFile(c.file) }
}
`},
		{"the parameter of a closure", "os", `
func TestX(t *testing.T) { load := func(name string) { _, _ = os.ReadFile(name) }; load(os.Args[0]) }
`},
		{"a method, which an interface may call", "os", `
type loader struct{}
func (loader) load(name string) { _, _ = os.ReadFile(name) }
func TestX(t *testing.T) { var l interface{ load(string) } = loader{}; l.load(os.Args[0]) }
`},
		{"several values from one call", "os strings", `
func TestX(t *testing.T) { _, p, _ := strings.Cut(os.Args[0], "="); _, _ = os.ReadFile(p) }
`},
		{"a result with a name", "os", `
func path() (p string) { p = "testdata/a.txt"; defer func() { p = os.Args[0] }(); return p }
func TestX(t *testing.T) { _, _ = os.ReadFile(path()) }
`},
		{"a package variable, which another file or the linker may set", "os", `
var path = "testdata/a.txt"
func TestX(t *testing.T) { _, _ = os.ReadFile(path) }
`},
		{"a path handed to a library", "log/syslog", `
const path = "testdata/a.txt"
func TestX(t *testing.T) { _, _ = syslog.Dial("", path, 0, "") }
`},
		{"a directory handed to a library", "archive/tar path/filepath", `
func TestX(t *testing.T) { root := filepath.Join("..", ".."); _, _ = tar.FileInfoHeader(nil, root) }
`},
		{"a path kept in a structure", "os", `
type tree struct{ root string }
func (t tree) read(name string) { _, _ = os.ReadFile(t.root + name) }
func TestX(t *testing.T) { tree{"../../docs"}.read("/laws.edn") }
`},
		{"a file that is not there", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join("testdata", "later.txt")) }
`},
		{"a file outside the module", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join("..", "..", "..", "x")) }
`},
		{"the whole module", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadDir(filepath.Join("..", "..")) }
`},
		{"another directory of the process", "os path/filepath", `
func TestX(t *testing.T) { _ = os.Chdir(t.TempDir()); _, _ = os.ReadFile(filepath.Join("testdata", "a.txt")) }
`},
		{"a way out of the scratch directory", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), "..", "..", "x")) }
`},
		{"a scratch directory in the module", "os path/filepath", `
func TestX(t *testing.T) { d, _ := os.MkdirTemp("testdata", "x"); _, _ = os.ReadFile(filepath.Join(d, os.Args[0])) }
`},
		{"an environment variable that may name another file", "os path/filepath", `
func TestX(t *testing.T) {
	path := filepath.Join("..", "..", "docs", "laws.edn")
	if other := os.Getenv("MADE_UP_NOT_SET"); other != "" { path = other }
	_, _ = os.ReadFile(path)
}
`},
		{"an element of a list that is changed", "os", `
func TestX(t *testing.T) { names := []string{"testdata/a.txt"}; names[0] = os.Args[0]; _, _ = os.ReadFile(names[0]) }
`},
		{"an element of a list that is handed on", "os", `
func fill(names []string) { names[0] = os.Args[0] }
func TestX(t *testing.T) { names := []string{"testdata/a.txt"}; fill(names); _, _ = os.ReadFile(names[0]) }
`},
		{"an element of a list that has another name", "os", `
func TestX(t *testing.T) { names := []string{"testdata/a.txt"}; same := names; same[0] = os.Args[0]; _, _ = os.ReadFile(names[0]) }
`},
		{"an element that is computed", "os", `
func TestX(t *testing.T) { _, _ = os.ReadFile([]string{"testdata/a.txt", os.Args[0]}[len(os.Args)%2]) }
`},
		{"an element of a map that grows", "os", `
func TestX(t *testing.T) {
	files := map[string]string{"x": "testdata/a.txt"}
	files["y"] = os.Args[0]
	_, _ = os.ReadFile(files["y"])
}
`},
		{"a key that a map is given", "log/syslog", `
func TestX(t *testing.T) {
	names := map[string]bool{}
	names["testdata/a.txt"] = true
	for name := range names { _, _ = syslog.Dial("", name, 0, "") }
}
`},
		{"the name of the directory of the run", "os path/filepath", `
func TestX(t *testing.T) { here, _ := filepath.Abs("."); _, _ = os.ReadFile(filepath.Join("testdata", filepath.Base(here))) }
`},
		{"a file that is written in the module", "os", `
func TestX(t *testing.T) { if os.WriteFile("testdata/a.txt", nil, 0o600) != nil { t.Fatal() } }
`},
		{"a file that a helper writes in the module", "os", `
func put(t *testing.T, path string) { if os.WriteFile(path, nil, 0o600) != nil { t.Fatal() } }
func TestX(t *testing.T) { put(t, "testdata/a.txt") }
func TestY(t *testing.T) { put(t, t.TempDir() + "/x") }
`},
		{"a relative path out of a directory of the run", "os path/filepath", `
func TestX(t *testing.T) {
	here, _ := os.Getwd()
	dir := t.TempDir()
	back, err := filepath.Rel(dir, here)
	if err != nil { t.Fatal(err) }
	_, _ = os.ReadFile(filepath.Join(dir, back + "/testdata", "a.txt"))
}
`},
		{"a computed name in a directory of the run", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), os.Args[0])) }
`},
		{"the environment in a directory of the run", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), os.Getenv("MADE_UP_BACK"), "a.txt")) }
`},
		{"the name of a subtest in a directory of the run", "os path/filepath", `
func TestX(t *testing.T) {
	t.Run(os.Args[0], func(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), t.Name())) })
}
`},
		{"the name of a subtest that is kept", "os path/filepath", `
func TestX(t *testing.T) {
	var sub *testing.T
	t.Run(os.Args[0], func(s *testing.T) { sub = s })
	_, _ = os.ReadFile(filepath.Join(t.TempDir(), sub.Name()))
}
`},
		{"a test that is run as a subtest", "os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), t.Name())) }
func TestY(t *testing.T) { t.Run(os.Args[0], TestX) }
`},
		{"two dots from two texts", "os path/filepath strconv", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), strconv.Itoa(1) + "/." + "./../../x")) }
`},
		{"a character by its number", "fmt os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), fmt.Sprintf("%c%c/x", 46, 46))) }
`},
		{"a format with a text", "fmt os path/filepath", `
func TestX(t *testing.T) { _, _ = os.ReadFile(filepath.Join(t.TempDir(), fmt.Sprintf("%s/x", os.Args[0]))) }
`},
		{"a relative path that a library changes", "os path/filepath strings", `
func TestX(t *testing.T) {
	here, _ := os.Getwd()
	dir := t.TempDir()
	back, _ := filepath.Rel(dir, here)
	_, _ = os.ReadFile(filepath.Join(dir, strings.TrimSpace(back), "testdata", "a.txt"))
}
`},
		{"a relative path from a function with a named result", "os path/filepath", `
func back(dir string) (p string) { here, _ := os.Getwd(); p, _ = filepath.Rel(dir, here); return p }
func TestX(t *testing.T) { dir := t.TempDir(); _, _ = os.ReadFile(filepath.Join(dir, back(dir), "testdata", "a.txt")) }
`},
		{"a relative path in a variable of the package", "os path/filepath", `
var back string
func TestX(t *testing.T) {
	here, _ := os.Getwd()
	dir := t.TempDir()
	back, _ = filepath.Rel(dir, here)
	_, _ = os.ReadFile(filepath.Join(dir, back, "testdata", "a.txt"))
}
`},
		{"a relative path that a helper changes", "os path/filepath strings", `
func read(dir, name string) { _, _ = os.ReadFile(filepath.Join(dir, strings.TrimSpace(name))) }
func TestX(t *testing.T) { here, _ := os.Getwd(); dir := t.TempDir(); back, _ := filepath.Rel(dir, here); read(dir, back + "/testdata/a.txt") }
`},
		{"a way up that a helper changes", "os path/filepath strings", `
func read(dir, name string) { _, _ = os.ReadFile(filepath.Join(dir, strings.TrimSpace(name))) }
func TestX(t *testing.T) { read(t.TempDir(), "../../x") }
`},
		{"a relative path that is one of two values", "os path/filepath", `
func TestX(t *testing.T) {
	here, _ := os.Getwd()
	dir := t.TempDir()
	back := os.Args[0]
	if testing.Short() { back, _ = filepath.Rel(dir, here) }
	_, _ = os.ReadFile(filepath.Join(dir, back, "testdata", "a.txt"))
}
`},
		{"a link out of a directory of the run", "os path/filepath", `
func TestX(t *testing.T) {
	here, _ := os.Getwd()
	link := filepath.Join(t.TempDir(), "link")
	_ = os.Symlink(here, link)
	_, _ = os.ReadFile(filepath.Join(link, "testdata", "a.txt"))
}
`},
		{"an environment variable that a test sets", "os", `
func TestX(t *testing.T) { t.Setenv("MADE_UP_SET", os.Args[0]); _, _ = os.ReadFile(os.Getenv("MADE_UP_SET")) }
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

// TestAPathThatAFileOutsideTheTestsReads: its directory is that of the test
// that runs, which this file does not say.
func TestAPathThatAFileOutsideTheTestsReads(t *testing.T) {
	dir := readsModule(t, "", "func TestX(t *testing.T) { Load() }\n")
	write(t, dir, "deep/reads/load.go", `package reads

import "os"

func read(name string) { _, _ = os.ReadFile(name) }

func Load() { read("testdata/a.txt") }
`)
	if got := filesReached(mustAnalyze(t, dir), "TestX"); len(got) == 0 || got[0] != "*" {
		t.Errorf("reads only %q", got)
	}
}

// TestAnEnvironmentVariableThatIsSet: the run of the tests may have another
// value than the plan, so the value of now says nothing.
func TestAnEnvironmentVariableThatIsSet(t *testing.T) {
	t.Setenv("MADE_UP_PATH", "testdata/b.txt")
	g := mustAnalyze(t, readsModule(t, "os", `
func TestX(t *testing.T) { _, _ = os.ReadFile(os.Getenv("MADE_UP_PATH")) }
`))
	if got := filesReached(g, "TestX"); len(got) == 0 || got[0] != "*" {
		t.Errorf("reads %q", got)
	}
}
