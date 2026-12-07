// Command trivycoverage fails when a Trivy scan of the Maven POMs does not list an artifact that
// Maven itself resolves. With --offline-scan, Trivy silently drops whatever is missing from the
// local Maven repository, so a clean scan proves nothing without this check.
//
// An artifact listed at another version is only reported: Trivy's POM resolution does not apply the
// aggregator's dependencyManagement to a sibling module's dependencies (Jackson 2 through
// seatflow-events). The image scans read the shipped jars and cover those versions.
//
// Run from the repository root, after
//
//	mvn -DskipTests package dependency:list -DincludeScope=runtime -DoutputFile=target/runtime-deps.txt
//
// for every Maven build, and a Trivy fs scan with --list-all-pkgs --format json:
//
//	go run tools/ci/trivycoverage/main.go trivy-packages.json
package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
)

const depsFile = "target/runtime-deps.txt"

// group:artifact:type[:classifier]:version:scope
var depLine = regexp.MustCompile(`^\s+([\w.\-]+):([\w.\-]+):[\w.\-]+(?::[\w.\-]+)?:([\w.\-]+):(?:compile|runtime)\b`)

type report struct {
	Results []struct {
		Target   string
		Packages []struct{ Name, Version string }
	}
}

func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: trivycoverage <trivy-report.json>")
		os.Exit(2)
	}
	if err := run(os.Args[1]); err != nil {
		fmt.Fprintln(os.Stderr, "trivy coverage:", err)
		os.Exit(1)
	}
}

func run(reportPath string) error {
	raw, err := os.ReadFile(reportPath)
	if err != nil {
		return err
	}
	var r report
	if err := json.Unmarshal(raw, &r); err != nil {
		return err
	}
	// module directory ("." for the root) -> packages Trivy listed for its pom.xml
	listed := map[string]map[string]bool{}
	for _, res := range r.Results {
		if path.Base(res.Target) != "pom.xml" {
			continue
		}
		pkgs := map[string]bool{}
		for _, p := range res.Packages {
			pkgs[p.Name+":"+p.Version] = true
		}
		listed[path.Dir(res.Target)] = pkgs
	}

	modules, checked, missing, otherVersion := 0, 0, 0, 0
	err = filepath.WalkDir(".", func(p string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || !strings.HasSuffix(filepath.ToSlash(p), depsFile) {
			return err
		}
		module := path.Dir(path.Dir(filepath.ToSlash(p)))
		deps, err := readDeps(p)
		if err != nil || len(deps) == 0 { // aggregator POMs have no dependencies
			return err
		}
		modules++
		own, ok := listed[module]
		if !ok {
			fmt.Printf("%s: Trivy has no result for its pom.xml\n", module)
			missing += len(deps)
			return nil
		}
		// A module's result does not expand sibling modules; the aggregator's result does.
		var aggregate map[string]bool
		for dir := module; dir != "." && aggregate == nil; {
			dir = path.Dir(dir)
			aggregate = listed[dir]
		}
		names := map[string]bool{}
		for _, pkgs := range []map[string]bool{own, aggregate} {
			for pkg := range pkgs {
				names[name(pkg)] = true
			}
		}
		for _, dep := range deps {
			checked++
			switch {
			case own[dep] || aggregate[dep]:
			case names[name(dep)]:
				fmt.Printf("%s: note: Trivy lists another version than Maven's %s\n", module, dep)
				otherVersion++
			default:
				fmt.Printf("%s: not listed by Trivy: %s\n", module, dep)
				missing++
			}
		}
		return nil
	})
	switch {
	case err != nil:
		return err
	case modules == 0:
		return errors.New("no " + depsFile + " found; run mvn dependency:list first")
	case missing > 0:
		return fmt.Errorf("%d dependencies Maven resolves are missing from the scan (incomplete Maven cache?)", missing)
	}
	fmt.Printf("trivy coverage: all %d runtime dependencies of %d modules are listed (%d at another version)\n",
		checked, modules, otherVersion)
	return nil
}

// name strips the version from group:artifact:version.
func name(pkg string) string { return pkg[:strings.LastIndex(pkg, ":")] }

func readDeps(p string) ([]string, error) {
	f, err := os.Open(p)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var deps []string
	s := bufio.NewScanner(f)
	for s.Scan() {
		if m := depLine.FindStringSubmatch(s.Text()); m != nil {
			deps = append(deps, m[1]+":"+m[2]+":"+m[3])
		}
	}
	return deps, s.Err()
}
