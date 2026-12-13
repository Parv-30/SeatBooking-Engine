package api_test

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/url"
	"strings"
	"testing"

	"seatflow/libs/platform/authn/authntest"
	"seatflow/services/audit/internal/api"
	"seatflow/services/audit/internal/store"
)

func TestItemsLinkToGrafana(t *testing.T) {
	const tid = "4bf92f3577b34da6a3ce929d0e0e4736"
	for name, c := range map[string]struct {
		base, traceID string
		linked        bool
	}{
		"valid id":           {"http://localhost:3000", tid, true},
		"trailing slash":     {"http://localhost:3000/", tid, true},
		"no base":            {"", tid, false},
		"no id":              {"http://localhost:3000", "", false},
		"short id":           {"http://localhost:3000", "abc", false},
		"upper case id":      {"http://localhost:3000", strings.ToUpper(tid), false},
		"id with a selector": {"http://localhost:3000", tid[:30] + `"}`, false},
	} {
		t.Run(name, func(t *testing.T) {
			v, sign := authntest.New(t)
			content, _ := json.Marshal(map[string]any{"traceId": c.traceID})
			f := &fake{rows: []store.Row{row("system", "", string(content))}}
			h := harness{api.NewRouter(f, v.Middleware(), slog.New(slog.NewJSONHandler(io.Discard, nil)), c.base), f, sign}
			for _, path := range []string{search, timeline} {
				w := h.do("GET", path, "admin")
				var body struct {
					Items []struct {
						Links *struct{ Trace, Logs string } `json:"links"`
					} `json:"items"`
				}
				if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil || len(body.Items) != 1 {
					t.Fatalf("%d %s %v", w.Code, w.Body, err)
				}
				links := body.Items[0].Links
				if !c.linked {
					if links != nil {
						t.Fatalf("links = %+v", links)
					}
					continue
				}
				if links == nil {
					t.Fatalf("no links: %s", w.Body)
				}
				for datasource, link := range map[string]string{"tempo": links.Trace, "loki": links.Logs} {
					u, err := url.Parse(link)
					if err != nil || !strings.HasPrefix(link, "http://localhost:3000/explore?") {
						t.Fatalf("%s link %q", datasource, link)
					}
					panes := u.Query().Get("panes")
					if !json.Valid([]byte(panes)) || !strings.Contains(panes, `"uid":"`+datasource+`"`) || !strings.Contains(panes, tid) {
						t.Fatalf("%s panes %s", datasource, panes)
					}
				}
			}
		})
	}
}
