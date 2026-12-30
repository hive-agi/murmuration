package main

import (
	"strings"
)

// uncertainReaders are symbols whose use makes the owner an uncertain lookup
// whatever the path: they read files, run programs or resolve paths by means
// the source does not bound.
var uncertainReaders = map[string]bool{
	"os.OpenRoot":                true,
	"os.OpenInRoot":              true,
	"os.CopyFS":                  true,
	"os.Symlink":                 true, // a temporary directory then leads elsewhere
	"os.Link":                    true,
	"syscall.Symlink":            true,
	"syscall.Link":               true,
	"os.Readlink":                true,
	"path/filepath.EvalSymlinks": true,
	"io/fs.WalkDir":              true,
	"io/fs.Glob":                 true,
	"io/fs.ReadFile":             true,
	"io/fs.ReadDir":              true,
	"text/template.ParseFiles":   true,
	"text/template.ParseGlob":    true,
	"html/template.ParseFiles":   true,
	"html/template.ParseGlob":    true,
	"net/http.ServeFile":         true,
	"net/http.Dir":               true,
	"crypto/tls.LoadX509KeyPair": true,
	"syscall.Open":               true,
	"syscall.Exec":               true,
	"syscall.Openat":             true,
	"syscall.ForkExec":           true,
	"os.StartProcess":            true,
	"os.FindProcess":             true,
	"plugin.Open":                true,
	"os.Executable":              true,
	"os.UserHomeDir":             true,
	"os.UserCacheDir":            true,
	"os.UserConfigDir":           true,
	"os.TempDir":                 true,
	"runtime.Caller":             true,
	"runtime.Callers":            true,

	// S7: archive and debug readers, and the TLS family. A method of
	// net/http's Server shares its package path and name with the package
	// function (Server.ListenAndServeTLS is net/http.ListenAndServeTLS here),
	// so one entry covers both.
	"archive/zip.OpenReader":     true,
	"debug/buildinfo.ReadFile":   true,
	"debug/elf.Open":             true,
	"debug/macho.Open":           true,
	"debug/pe.Open":              true,
	"debug/plan9obj.Open":        true,
	"net/http.ListenAndServeTLS": true,
	"net/http.ServeTLS":          true,
}

// uncertainReaderPackages are packages whose any use makes the owner an
// uncertain lookup: running a program or reading the build context is never
// bounded by a name in the source.
var uncertainReaderPackages = map[string]bool{
	"os/exec":  true,
	"go/build": true,

	"golang.org/x/tools/go/packages":              true,
	"golang.org/x/tools/go/analysis/analysistest": true,
	"golang.org/x/sys/unix":                       true,
}

// templateMethods are the template methods that read files: an interface
// method's name on a template value. Both packages carry the same names.
var templateMethods = map[string]bool{
	"ParseFiles": true,
	"ParseGlob":  true,
	"ParseFS":    true,
}

// uncertainReaderEdges: any use of the constructs above makes its owner an
// uncertain lookup, so the owner's tests always run.
func (a *analyzer) uncertainReaderEdges(paths []string) {
	for _, path := range paths {
		p := a.pkgs[path]
		if p.TypesInfo == nil {
			continue
		}
		for ident, obj := range p.TypesInfo.Uses {
			if obj == nil || obj.Pkg() == nil {
				continue
			}
			ip := obj.Pkg().Path()
			hit := uncertainReaders[ip+"."+obj.Name()]
			if uncertainReaderPackages[ip] {
				hit = true
			}
			if !hit && templateMethods[obj.Name()] && strings.HasSuffix(ip, "/template") {
				hit = true
			}
			if !hit {
				continue
			}
			pos := a.fset.Position(ident.Pos())
			rel := a.rel(pos.Filename)
			for _, owner := range a.ownersAt(rel, pos.Offset) {
				a.uncertain(owner, ident.Pos(), ip+"."+obj.Name())
			}
		}
	}
}
