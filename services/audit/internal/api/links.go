package api

import (
	"encoding/json"
	"net/url"
	"regexp"
	"strings"
)

// Links open one event's trace and log lines in Grafana Explore.
type Links struct {
	Trace string `json:"trace"`
	Logs  string `json:"logs"`
}

// A trace id is the only recorded text that goes into a link.
var traceID = regexp.MustCompile(`^[0-9a-f]{32}$`)

// withLinks adds the links to every item that has a trace id. An empty base adds none.
func withLinks(base string, items []Item) []Item {
	if base == "" {
		return items
	}
	for i := range items {
		id := items[i].TraceID
		if !traceID.MatchString(id) {
			continue
		}
		items[i].Links = &Links{
			Trace: explore(base, "tempo", map[string]any{"queryType": "traceql", "query": id}),
			Logs:  explore(base, "loki", map[string]any{"expr": `{service_name=~".+"} |= "` + id + `"`}),
		}
	}
	return items
}

// explore is the URL of one Explore pane on the data source with that uid (the type has the same name).
func explore(base, datasource string, query map[string]any) string {
	query["refId"] = "A"
	query["datasource"] = map[string]string{"type": datasource, "uid": datasource}
	panes, _ := json.Marshal(map[string]any{"a": map[string]any{ // strings only: cannot fail
		"datasource": datasource,
		"queries":    []any{query},
		"range":      map[string]string{"from": "now-24h", "to": "now"},
	}})
	v := url.Values{"schemaVersion": {"1"}, "orgId": {"1"}, "panes": {string(panes)}}
	return strings.TrimRight(base, "/") + "/explore?" + v.Encode()
}
