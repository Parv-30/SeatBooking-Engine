package main

import (
	"bufio"
	"net/url"
	"os"
	"path/filepath"
	"strings"
)

// loadDotEnv reads deploy/compose/.env from the nearest ancestor directory that
// has it. Values are never printed.
func loadDotEnv() map[string]string {
	out := map[string]string{}
	dir, err := os.Getwd()
	if err != nil {
		return out
	}
	for {
		f, err := os.Open(filepath.Join(dir, "deploy", "compose", ".env"))
		if err == nil {
			defer f.Close()
			sc := bufio.NewScanner(f)
			for sc.Scan() {
				line := strings.TrimSpace(sc.Text())
				if line == "" || strings.HasPrefix(line, "#") {
					continue
				}
				if k, v, ok := strings.Cut(line, "="); ok {
					out[strings.TrimSpace(k)] = strings.Trim(strings.TrimSpace(v), `"'`)
				}
			}
			return out
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return out
		}
		dir = parent
	}
}

func first(vs ...string) string {
	for _, v := range vs {
		if v != "" {
			return v
		}
	}
	return ""
}

// pgURL builds a connection URL for user from the environment / .env defaults
// of the local Compose stack. extra is merged into the query string.
func pgURL(env map[string]string, user, password string, extra map[string]string) string {
	host := first(os.Getenv("POSTGRES_HOST"), env["POSTGRES_HOST"], "127.0.0.1")
	port := first(os.Getenv("POSTGRES_HOST_PORT"), env["POSTGRES_HOST_PORT"], "5432")
	db := first(os.Getenv("POSTGRES_DB"), env["POSTGRES_DB"], "seatflow")
	u := url.URL{Scheme: "postgres", User: url.UserPassword(user, password), Host: host + ":" + port, Path: "/" + db}
	q := url.Values{}
	for k, v := range extra {
		q.Set(k, v)
	}
	u.RawQuery = q.Encode()
	return u.String()
}
