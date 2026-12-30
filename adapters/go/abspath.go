package main

import (
	"path/filepath"
	"strings"
)

// runDir stands in front of a relative path that filepath.Abs made absolute: the
// directory of the test that runs, which is not known here.
const runDir = "\x00"

// absolute is filepath.Abs.
func absolute(s string) string {
	if filepath.IsAbs(s) {
		return filepath.Clean(s)
	}
	return runDir + filepath.Clean(strings.TrimPrefix(s, runDir))
}

// changePath applies a function of pathChanges to one path, or answers false
// when the result depends on the name of the directory of the run.
func changePath(name, s string) (string, bool) {
	below, abs := strings.CutPrefix(s, runDir)
	switch {
	case !abs:
		return pathChanges[name](s), true
	case name == "path/filepath.Base":
		return "", false
	case name == "path/filepath.Dir":
		return runDir + filepath.Join(below, ".."), below == filepath.Clean(below)
	}
	return runDir + pathChanges[name](below), true
}

// joinPaths is filepath.Join of two paths; false as for changePath.
func joinPaths(s, t string) (string, bool) {
	if strings.HasPrefix(t, runDir) {
		return "", false
	}
	if below, abs := strings.CutPrefix(s, runDir); abs {
		return runDir + filepath.Join(below, t), true
	}
	return filepath.Join(s, t), true
}

// addTexts is s + t; false as for changePath.
func addTexts(s, t string) (string, bool) {
	if strings.HasPrefix(t, runDir) {
		return "", false
	}
	if below, abs := strings.CutPrefix(s, runDir); abs && t != "" && t[0] != '/' {
		// the text goes on with the last name of the path, which is not written
		if last := below[strings.LastIndex(below, "/")+1:]; last == "." || last == ".." {
			return "", false
		}
	}
	return s + t, true
}
