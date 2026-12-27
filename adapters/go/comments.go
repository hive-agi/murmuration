package main

import (
	"go/ast"
	"go/scanner"
	"go/token"
	"strings"
)

// commentKeepSet is the set of comment byte offsets of a file that the package
// text keeps: the directives the compiler reads, and the cgo preamble of
// import "C" (the doc comment of the import declaration or of the spec).
func (a *analyzer) commentKeepSet(f *ast.File) map[int]bool {
	keep := map[int]bool{}
	for _, cg := range f.Comments {
		for _, c := range cg.List {
			if isDirective(c.Text) {
				keep[a.offset(c.Pos())] = true
			}
		}
	}
	for _, d := range f.Decls {
		gd, ok := d.(*ast.GenDecl)
		if !ok || gd.Tok != token.IMPORT {
			continue
		}
		for _, spec := range gd.Specs {
			is, ok := spec.(*ast.ImportSpec)
			if !ok || is.Path == nil || is.Path.Value != `"C"` {
				continue
			}
			for _, cg := range []*ast.CommentGroup{gd.Doc, is.Doc} {
				if cg == nil {
					continue
				}
				for _, c := range cg.List {
					keep[a.offset(c.Pos())] = true
				}
			}
		}
	}
	return keep
}

// stripComments blanks every comment of the text except those in keep, with
// spaces and the newlines kept, so every offset of the text still means what
// it meant. go/scanner decides what a comment is: slashes inside a raw or an
// interpreted string are not comments, and block comments go whole.
//
// The keep set is keyed by the token.Pos of the comment, which for the file
// parsed on its own is its byte offset plus the file base; with one file per
// parse the two differ by a constant, so the caller passes offsets.
func stripComments(text string, keep map[int]bool) string {
	fset := token.NewFileSet()
	f := fset.AddFile("", fset.Base(), len(text))
	var s scanner.Scanner
	s.Init(f, []byte(text), func(token.Position, string) {}, scanner.ScanComments)
	out := []byte(text)
	for {
		pos, tok, lit := s.Scan()
		if tok == token.EOF {
			break
		}
		if tok != token.COMMENT {
			continue
		}
		off := f.Offset(pos)
		if keep[off] || keep[off+1] {
			continue
		}
		for i := off; i < off+len(lit) && i < len(out); i++ {
			if out[i] != '\n' && out[i] != '\r' {
				out[i] = ' '
			}
		}
	}
	return string(out)
}

// isDirective: a comment the compiler reads: //go:..., //export, //line and
// the old //+build form, and the block-form line directive /*line f:n*/ (S9).
func isDirective(comment string) bool {
	for _, prefix := range []string{"//go:", "//export", "//line ", "//+build", "/*line "} {
		if strings.HasPrefix(comment, prefix) {
			return true
		}
	}
	return false
}
