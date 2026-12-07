// Command schemacheck fails when schemas in -new are not backward compatible with -base.
// A new typed property on an open schema is a warning, and fails only if no
// valid payload fixture in -fixtures carries it.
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
	fixtureDir := flag.String("fixtures", "", "directory with the valid payload fixtures, <EventType>[.<case>].json")
	flag.Parse()
	if *baseDir == "" || *newDir == "" {
		fmt.Fprintln(os.Stderr, "usage: schemacheck -base <dir> -new <dir> [-fixtures <dir>]")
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
		report, err := compat.Compare(oldRaw, newRaw)
		if err != nil {
			fmt.Fprintf(os.Stderr, "%s: %v\n", name, err)
			os.Exit(2)
		}
		violations := report.Violations
		for _, a := range report.Additions {
			fmt.Printf("WARN %s %s: new typed property on an open schema; no producer may have sent this name with another shape\n", name, a)
		}
		fixtures, err := readFixtures(*fixtureDir, compat.EventType(name))
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		unbacked, err := compat.Unbacked(report.Additions, fixtures)
		if err != nil {
			fmt.Fprintf(os.Stderr, "%s: %v\n", name, err)
			os.Exit(2)
		}
		for _, a := range unbacked {
			violations = append(violations, a.String()+": new property has no valid fixture")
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

// readFixtures returns the valid fixtures of one event type.
func readFixtures(dir, eventType string) ([][]byte, error) {
	if dir == "" || eventType == "" {
		return nil, nil
	}
	files, err := filepath.Glob(filepath.Join(dir, eventType+".*json"))
	if err != nil {
		return nil, err
	}
	var out [][]byte
	for _, f := range files {
		raw, err := os.ReadFile(f)
		if err != nil {
			return nil, err
		}
		out = append(out, raw)
	}
	return out, nil
}
