package main

import (
	"bufio"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// loadDotEnv reads SEATFLOW_ENV_FILE (a second stack) if set, else
// deploy/compose/.env from the nearest ancestor directory that has it. Values are
// never printed.
func loadDotEnv() map[string]string {
	out := map[string]string{}
	if path := os.Getenv("SEATFLOW_ENV_FILE"); path != "" {
		readEnvFile(path, out)
		return out
	}
	dir, err := os.Getwd()
	if err != nil {
		return out
	}
	for {
		if readEnvFile(filepath.Join(dir, "deploy", "compose", ".env"), out) {
			return out
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return out
		}
		dir = parent
	}
}

func readEnvFile(path string, out map[string]string) bool {
	f, err := os.Open(path)
	if err != nil {
		return false
	}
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
	return true
}

// moneySettings resolves `reconcile -money`'s settings: the environment first, then the .env file.
func moneySettings() (moneyConfig, error) {
	if path := os.Getenv("SEATFLOW_ENV_FILE"); path != "" && !readEnvFile(path, map[string]string{}) {
		return moneyConfig{}, errors.New("cannot read SEATFLOW_ENV_FILE")
	}
	env := loadDotEnv()
	setting := func(name string) string { return first(os.Getenv(name), env[name]) }
	cfg := moneyConfig{
		dbURL:       setting("RECONCILE_DB_URL"),
		providerURL: first(setting("PROVIDER_API_URL"), "http://127.0.0.1:"+first(setting("RECONCILE_LEDGER_HOST_PORT"), "8097")),
		providerKey: setting("PROVIDER_API_KEY"),
		lag:         reportLag,
	}
	if v := setting("RESERVE_HARD_CAP"); v != "" {
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			return cfg, errors.New("RESERVE_HARD_CAP is not a positive duration")
		}
		cfg.hardCap = d
	}
	password := setting("RECONCILE_DB_PASSWORD")
	if cfg.dbURL == "" {
		if password == "" {
			return cfg, errors.New("no database settings: set RECONCILE_DB_URL or RECONCILE_DB_PASSWORD (deploy/compose/.env)")
		}
		cfg.dbURL = pgURL(env, "reconcile_ro", password, nil)
	}
	if u, err := url.Parse(cfg.dbURL); err == nil && u.User != nil {
		if p, ok := u.User.Password(); ok {
			cfg.secrets = append(cfg.secrets, p, url.QueryEscape(p))
		}
	}
	cfg.secrets = append(cfg.secrets, password, cfg.providerKey)
	if cfg.providerKey == "" {
		return cfg, errors.New("no provider key: set PROVIDER_API_KEY (deploy/compose/.env)")
	}
	return cfg, nil
}

func first(vs ...string) string {
	for _, v := range vs {
		if v != "" {
			return v
		}
	}
	return ""
}

// redisAddr is REDIS_ADDR, else the loopback port the stack publishes (REDIS_HOST_PORT, from the environment or
// the env file), so a second stack's env file is enough to compare against its own Redis.
func redisAddr(env map[string]string) string {
	port := first(os.Getenv("REDIS_HOST_PORT"), env["REDIS_HOST_PORT"], "6379")
	return first(os.Getenv("REDIS_ADDR"), env["REDIS_ADDR"], "127.0.0.1:"+port)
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
