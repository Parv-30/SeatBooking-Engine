// Command schemacheck fails when schemas in -new are not backward compatible with -base.
package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"

	"seatflow/libs/events/compat"
)

func main() {
	baseDir := flag.String("base", "", "directory with the baseline *.json schemas")
	newDir := flag.String("new", "", "directory with the candidate *.json schemas")
	flag.Parse()
	if *baseDir == "" || *newDir == "" {
		fmt.Fprintln(os.Stderr, "usage: schemacheck -base <dir> -new <dir>")
		os.Exit(2)
	}

	files, err := filepath.Glob(filepath.Join(*baseDir, "*.json"))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	// Payload schemas live one level down; a missing baseline directory is fine
	// (payload schemas may be new), a removed baseline file is still reported.
	payloadFiles, err := filepath.Glob(filepath.Join(*baseDir, "payloads", "*.json"))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}

	if len(files) == 0 {
		fmt.Fprintf(os.Stderr, "schemacheck: no *.json baseline schemas found in -base %q (missing or empty directory); refusing to pass vacuously\n", *baseDir)
		os.Exit(2)
	}

	files = append(files, payloadFiles...)

	failed := false
	for _, baseFile := range files {
		name, err := filepath.Rel(*baseDir, baseFile)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		name = filepath.ToSlash(name)
		oldRaw, err := os.ReadFile(baseFile)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		newRaw, err := os.ReadFile(filepath.Join(*newDir, name))
		if os.IsNotExist(err) {
			fmt.Printf("FAIL %s: schema file removed\n", name)
			failed = true
			continue
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		violations, err := compat.Check(oldRaw, newRaw)
		if err != nil {
			fmt.Fprintf(os.Stderr, "%s: %v\n", name, err)
			os.Exit(2)
		}
		if len(violations) == 0 {
			fmt.Printf("ok   %s\n", name)
			continue
		}
		failed = true
		for _, v := range violations {
			fmt.Printf("FAIL %s %s\n", name, v)
		}
	}
	if failed {
		fmt.Println("backward-incompatible schema change: add a new versioned schema file instead")
		os.Exit(1)
	}
}
