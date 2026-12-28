package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"strings"
)

func main() {
	dir := flag.String("dir", ".", "module root to analyse")
	tags := flag.String("tags", "", "comma-separated build tags")
	old := flag.Bool("old", false, "dir is an exported old revision, without the files git ignores: go on when a package does not load")
	flag.Parse()
	var list []string
	for _, t := range strings.Split(*tags, ",") {
		if t = strings.TrimSpace(t); t != "" {
			list = append(list, t)
		}
	}
	g, err := analyzeRevision(*dir, list, *old)
	if err != nil {
		fmt.Fprintln(os.Stderr, "murmuration-go:", err)
		os.Exit(1)
	}
	enc := json.NewEncoder(os.Stdout)
	enc.SetEscapeHTML(false)
	enc.SetIndent("", "  ")
	if err := enc.Encode(g); err != nil {
		fmt.Fprintln(os.Stderr, "murmuration-go:", err)
		os.Exit(1)
	}
}
