// Package api is the admin read API of the audit trail. Customer identifiers never leave it unmasked,
// and every request by an authenticated caller is recorded in the trail before anything is returned.
package api

import (
	"bytes"
	"encoding/json"
	"strings"
	"time"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/store"
)

// Item is one row as the API shows it. Actor, the ids and Payload come from the recorded event.
type Item struct {
	ID            int64           `json:"id"`
	Producer      string          `json:"producer"`
	AggregateID   string          `json:"aggregateId"`
	ChainIndex    int64           `json:"chainIndex"`
	Kind          string          `json:"kind"`
	Seq           int64           `json:"aggregateSeq"`
	SeqTo         int64           `json:"aggregateSeqTo"`
	EventID       string          `json:"eventId,omitempty"`
	Type          string          `json:"type"`
	OccurredAt    time.Time       `json:"occurredAt"`
	RecordedAt    time.Time       `json:"recordedAt"`
	Actor         *events.Actor   `json:"actor,omitempty"`
	CorrelationID string          `json:"correlationId,omitempty"`
	CausationID   string          `json:"causationId,omitempty"`
	TraceID       string          `json:"traceId,omitempty"`
	Payload       json.RawMessage `json:"payload,omitempty"`
	Links         *Links          `json:"links,omitempty"` // only with GRAFANA_BASE_URL
}

// Mask shows one row with its customer identifiers masked.
func Mask(row store.Row) Item { return MaskAll([]store.Row{row})[0] }

// MaskAll masks every customer identifier that any of the rows names, in all of them. There is no unmask.
// Admin, support and system actor ids stay readable.
func MaskAll(rows []store.Row) []Item {
	docs := make([]map[string]any, len(rows))
	ids := map[string]bool{}
	for i, r := range rows {
		dec := json.NewDecoder(strings.NewReader(r.Canonical))
		dec.UseNumber()
		_ = dec.Decode(&docs[i]) // content that no longer decodes is not shown at all
		if r.UserID != "" {
			ids[r.UserID] = true
		}
		actor, _ := docs[i]["actor"].(map[string]any)
		if role, _ := actor["role"].(string); role == "customer" || r.ActorRole == "customer" {
			if id, _ := actor["id"].(string); id != "" {
				ids[id] = true
			}
		}
		collectUserIDs(docs[i], ids)
	}
	m := masker(ids)
	items := make([]Item, len(rows))
	for i, r := range rows {
		doc, _ := m.walk(docs[i]).(map[string]any)
		str := func(key string) string {
			s, _ := doc[key].(string)
			return s
		}
		item := Item{ID: r.ID, Producer: m.text(r.Producer), AggregateID: m.text(r.AggregateID),
			ChainIndex: r.ChainIndex, Kind: r.Kind, Seq: r.Seq, SeqTo: r.SeqTo, EventID: m.text(r.EventID),
			Type: m.text(r.Type), OccurredAt: r.OccurredAt.UTC(), RecordedAt: r.RecordedAt.UTC(),
			CorrelationID: str("correlationId"), CausationID: str("causationId"), TraceID: str("traceId")}
		if actor, ok := doc["actor"].(map[string]any); ok {
			id, _ := actor["id"].(string)
			role, _ := actor["role"].(string)
			item.Actor = &events.Actor{ID: id, Role: role}
		}
		if payload, ok := doc["payload"]; ok {
			var buf bytes.Buffer
			enc := json.NewEncoder(&buf)
			enc.SetEscapeHTML(false)
			if enc.Encode(payload) == nil {
				item.Payload = bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
			}
		}
		items[i] = item
	}
	return items
}

// Activity is one row of a recent list: what to pick and enough to recognise it. No payload.
type Activity struct {
	BookingID     string    `json:"bookingId,omitempty"`
	ShowID        string    `json:"showId,omitempty"`
	Customer      string    `json:"customer,omitempty"` // masked, in the customer list only
	CorrelationID string    `json:"correlationId,omitempty"`
	Type          string    `json:"type"`
	OccurredAt    time.Time `json:"occurredAt"`
}

// Activities shows the rows of one recent list, masked like every other answer.
func Activities(by string, rows []store.Row) []Activity {
	ids := masker{}
	for _, r := range rows {
		if r.UserID != "" {
			ids[r.UserID] = true
		}
	}
	out := make([]Activity, len(rows))
	for i, item := range MaskAll(rows) {
		r := rows[i]
		a := Activity{Type: item.Type, OccurredAt: item.OccurredAt}
		switch by {
		case "booking":
			a.BookingID, a.ShowID = ids.text(r.BookingID), ids.text(r.ShowID)
		case "show":
			a.ShowID = ids.text(r.ShowID)
		case "customer":
			a.BookingID, a.ShowID = ids.text(r.BookingID), ids.text(r.ShowID)
			a.Customer = hidden(r.UserID)
		case "request":
			a.CorrelationID = ids.text(r.CorrelationID)
		}
		out[i] = a
	}
	return out
}

func collectUserIDs(v any, ids map[string]bool) {
	switch t := v.(type) {
	case map[string]any:
		for k, c := range t {
			if id, ok := c.(string); ok && k == "userId" && id != "" {
				ids[id] = true
			}
			collectUserIDs(c, ids)
		}
	case []any:
		for _, c := range t {
			collectUserIDs(c, ids)
		}
	}
}

// masker is the set of identifiers to hide.
type masker map[string]bool

// hidden keeps the first 8 characters, or nothing of an id that short.
func hidden(id string) string {
	if r := []rune(id); len(r) > 8 {
		return string(r[:8]) + "****"
	}
	return "****"
}

// text hides an identifier that is the whole string and, for one long enough not to be an ordinary word,
// one inside a longer string (a Redis key, an idempotency key).
func (m masker) text(s string) string {
	if m[s] {
		return hidden(s)
	}
	for id := range m {
		if len(id) >= 16 {
			s = strings.ReplaceAll(s, id, hidden(id))
		}
	}
	return s
}

func (m masker) walk(v any) any {
	switch t := v.(type) {
	case string:
		return m.text(t)
	case map[string]any:
		out := make(map[string]any, len(t))
		for k, c := range t {
			switch {
			case k == "userId" && c != nil:
				if id, ok := c.(string); ok {
					out[m.text(k)] = hidden(id)
				} else {
					out[m.text(k)] = "****"
				}
			default:
				out[m.text(k)] = m.walk(c)
			}
		}
		return out
	case []any:
		for i, c := range t {
			t[i] = m.walk(c)
		}
		return t
	}
	return v
}
