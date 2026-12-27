package main

import (
	"os"
	"path/filepath"
	"sort"
	"strings"
)

// dirNode is one directory of a directory-and-file tree read beneath a subject
// directory: the files directly inside it and the directories directly inside
// it, all module-relative, directories with the trailing slash of their subject
// ids.
type dirNode struct {
	rel   string
	files []string
	dirs  []string
}

// addDirSubject adds the directory subject "file:<dir>/" (dir with a trailing
// slash, module-relative) and, for every directory it holds, one directory
// subject per level with reads-resource edges from each directory to the files
// directly beneath it. Files that have no subject yet get one the way
// fileReadEdges makes them. .git is skipped. It answers false when a directory
// cannot be read: the caller then falls back to an uncertain lookup, and
// nothing was added.
func (a *analyzer) addDirSubject(dir string) bool {
	dir = strings.TrimSuffix(dir, "/") + "/"
	// a directory whose walk or file read once failed must fail for every
	// caller, and no half-built subject may remain under it (T1)
	if a.dirFailed[dir] {
		return false
	}
	if a.subjectIDs["file:"+dir] {
		return true
	}
	nodes, ok := a.readDirTree(dir)
	if !ok {
		a.dirFailed[dir] = true
		return false
	}
	// read every new file beneath the directory before adding anything: one
	// file that cannot be read fails the whole directory and leaves nothing
	type pendingFile struct {
		rel  string
		body string
	}
	var pending []pendingFile
	seen := map[string]bool{}
	for _, n := range nodes {
		for _, f := range n.files {
			if a.fileSubjects[f] || seen[f] {
				continue
			}
			body, ok := a.readFileBody(f)
			if !ok {
				a.dirFailed[dir] = true
				return false
			}
			seen[f] = true
			pending = append(pending, pendingFile{f, body})
		}
	}
	// one directory subject per level, sorted so the graph is stable
	sort.Slice(nodes, func(i, j int) bool { return nodes[i].rel < nodes[j].rel })
	for _, n := range nodes {
		a.fileSubjects[n.rel] = true
		a.subjects = append(a.subjects, Subject{
			ID: "file:" + n.rel, Kind: "file", Lang: lang, File: strings.TrimSuffix(n.rel, "/"),
			Interface: "", Body: a.dirBody(n.rel),
		})
		a.subjectIDs["file:"+n.rel] = true
	}
	for _, f := range pending {
		a.addFileSubjectBody(f.rel, f.body)
	}
	for _, n := range nodes {
		for _, childDir := range n.dirs {
			a.addEdge(Edge{From: "file:" + n.rel, To: "file:" + childDir, Kind: "reads-resource",
				On: "body", Source: "analysis", Confidence: "seen"})
		}
		for _, childFile := range n.files {
			a.addEdge(Edge{From: "file:" + n.rel, To: "file:" + childFile, Kind: "reads-resource",
				On: "body", Source: "analysis", Confidence: "seen"})
		}
	}
	return true
}

// readDirTree walks the directory and everything beneath it, skipping .git. It
// answers every directory node of the subtree, or false when any directory
// cannot be read.
func (a *analyzer) readDirTree(dir string) ([]dirNode, bool) {
	// a directory that goes through a symbolic link, or any link beneath it,
	// is an uncertain lookup of the owner (S6)
	if a.goesThroughSymlink(strings.TrimSuffix(filepath.Join(a.root, filepath.FromSlash(dir)), "/")) {
		return nil, false
	}
	var nodes []dirNode
	var walk func(rel string) bool
	walk = func(rel string) bool {
		abs := filepath.Join(a.root, filepath.FromSlash(rel))
		entries, err := os.ReadDir(abs)
		if err != nil {
			return false
		}
		node := dirNode{rel: rel}
		for _, e := range entries {
			name := e.Name()
			// Q2: a directory walk leaves out an entry named .git, directory
			// or file; the directory text does not name it either
			if name == ".git" {
				continue
			}
			if e.IsDir() {
				child := rel + name + "/"
				if a.goesThroughSymlink(filepath.Join(abs, name)) {
					return false
				}
				node.dirs = append(node.dirs, child)
				if !walk(child) {
					return false
				}
				continue
			}
			if e.Type()&os.ModeSymlink != 0 {
				return false
			}
			node.files = append(node.files, rel+name)
		}
		sort.Strings(node.dirs)
		sort.Strings(node.files)
		nodes = append(nodes, node)
		return true
	}
	if !walk(dir) {
		return nil, false
	}
	return nodes, true
}

// dirBody is the body text of a directory subject: the sorted names of what it
// holds directly, so adding or removing an entry moves the directory above it.
func (a *analyzer) dirBody(dir string) string {
	abs := filepath.Join(a.root, filepath.FromSlash(strings.TrimSuffix(dir, "/")))
	entries, err := os.ReadDir(abs)
	if err != nil {
		return ""
	}
	var names []string
	for _, e := range entries {
		if e.Name() != ".git" {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	return strings.Join(names, "\n")
}
