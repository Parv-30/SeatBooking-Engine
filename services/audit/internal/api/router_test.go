package api_test

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"testing"

	"seatflow/libs/events"
	"seatflow/libs/platform/authn/authntest"
	"seatflow/services/audit/internal/api"
	"seatflow/services/audit/internal/store"
)

type record struct {
	actor  events.Actor
	access store.Access
}

type fake struct {
	rows                []store.Row
	queryErr, recordErr error
	filters             []store.Filter
	timelines           []string
	recents             []string
	records             []record
	onRecord            func()
}

func (f *fake) Search(_ context.Context, q store.Filter) ([]store.Row, error) {
	f.filters = append(f.filters, q)
	return f.rows, f.queryErr
}

func (f *fake) Timeline(_ context.Context, bookingID string) ([]store.Row, error) {
	f.timelines = append(f.timelines, bookingID)
	return f.rows, f.queryErr
}

func (f *fake) Recent(_ context.Context, by string, limit int) ([]store.Row, error) {
	f.recents = append(f.recents, by+":"+strconv.Itoa(limit))
	return f.rows, f.queryErr
}

func (f *fake) Record(ctx context.Context, actor events.Actor, a store.Access) error {
	if f.onRecord != nil {
		f.onRecord()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	f.records = append(f.records, record{actor, a})
	return f.recordErr
}

const (
	search   = "/admin/v1/audit/events?showId=s1"
	timeline = "/admin/v1/audit/bookings/b1/timeline"
)

func secretRow() store.Row {
	r := row("system", "", `{"actor":{"id":"seat","role":"system"},"payload":{"showId":"SECRET-SHOW"}}`)
	r.ID = 41
	return r
}

type harness struct {
	h     http.Handler
	store *fake
	token func(azp, role string) string
}

func newHarness(t *testing.T) harness {
	t.Helper()
	v, sign := authntest.New(t)
	f := &fake{rows: []store.Row{secretRow()}}
	return harness{api.NewRouter(f, v.Middleware(), slog.New(slog.NewJSONHandler(io.Discard, nil)), ""), f, sign}
}

func (h harness) do(method, path, role string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, nil)
	if role != "" {
		req.Header.Set("Authorization", "Bearer "+h.token("seatflow-dev-cli", role))
	}
	w := httptest.NewRecorder()
	h.h.ServeHTTP(w, req)
	return w
}

func code(w *httptest.ResponseRecorder) string {
	var body struct {
		Code string `json:"code"`
	}
	_ = json.Unmarshal(w.Body.Bytes(), &body)
	return body.Code
}

func (h harness) recorded(t *testing.T, want store.Access, role string) {
	t.Helper()
	if len(h.store.records) != 1 {
		t.Fatalf("records = %+v", h.store.records)
	}
	got := h.store.records[0]
	if got.access != want || got.actor != (events.Actor{ID: "caller-1", Role: role}) {
		t.Fatalf("recorded %+v by %+v, want %+v by %s", got.access, got.actor, want, role)
	}
}

func TestNoTokenIsRefusedAndNotRecorded(t *testing.T) {
	for _, path := range []string{search, timeline} {
		h := newHarness(t)
		if w := h.do("GET", path, ""); w.Code != 401 || strings.Contains(w.Body.String(), "SECRET") {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body)
		}
		if len(h.store.records)+len(h.store.filters)+len(h.store.timelines) != 0 {
			t.Fatalf("%s touched the store", path)
		}
	}
}

func TestOnlyAdminsReadAndRefusalsAreRecorded(t *testing.T) {
	for role, actorRole := range map[string]string{"customer": "customer", "support": "support", "service": "system"} {
		for _, path := range []string{search, timeline} {
			// A refusal stays a refusal when it cannot be recorded.
			for _, recordErr := range []error{nil, errors.New("down")} {
				h := newHarness(t)
				h.store.recordErr = recordErr
				w := h.do("GET", path, role)
				if w.Code != 403 || code(w) != "FORBIDDEN" || strings.Contains(w.Body.String(), "SECRET") {
					t.Fatalf("%s %s: %d %s", role, path, w.Code, w.Body)
				}
				if len(h.store.filters)+len(h.store.timelines) != 0 {
					t.Fatalf("%s %s queried the trail", role, path)
				}
				want := store.Access{Action: "SEARCH", Filter: "showId", Value: "s1", Limit: 50, Result: "FORBIDDEN"}
				if path == timeline {
					want = store.Access{Action: "TIMELINE", Filter: "bookingId", Value: "b1", Result: "FORBIDDEN"}
				}
				h.recorded(t, want, actorRole)
			}
		}
	}
}

func TestAdminSearchIsRecordedBeforeAnythingIsWritten(t *testing.T) {
	h := newHarness(t)
	w := httptest.NewRecorder()
	h.store.onRecord = func() {
		if w.Body.Len() != 0 {
			t.Error("response written before the search was recorded")
		}
	}
	req := httptest.NewRequest("GET", search+"&afterId=7", nil)
	req.Header.Set("Authorization", "Bearer "+h.token("x", "admin"))
	h.h.ServeHTTP(w, req)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "SECRET-SHOW") || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("%d %v %s", w.Code, w.Header(), w.Body)
	}
	if !slices.Equal(h.store.filters, []store.Filter{{ShowID: "s1", AfterID: 7, Limit: 50}}) {
		t.Fatalf("filters = %+v", h.store.filters)
	}
	h.recorded(t, store.Access{Action: "SEARCH", Filter: "showId", Value: "s1", Limit: 50, AfterID: 7, Result: "OK", Rows: 1}, "admin")
}

func TestEachFilterReachesItsColumn(t *testing.T) {
	for name, want := range map[string]store.Filter{
		"bookingId": {BookingID: "v", Limit: 50}, "showId": {ShowID: "v", Limit: 50},
		"userId": {UserID: "v", Limit: 50}, "correlationId": {CorrelationID: "v", Limit: 50},
		"customerOfBooking": {CustomerOfBooking: "v", Limit: 50},
	} {
		h := newHarness(t)
		if w := h.do("GET", "/admin/v1/audit/events?"+name+"=v", "admin"); w.Code != 200 {
			t.Fatalf("%s: %d %s", name, w.Code, w.Body)
		}
		if !slices.Equal(h.store.filters, []store.Filter{want}) {
			t.Fatalf("%s: filters = %+v", name, h.store.filters)
		}
	}
}

func TestPaging(t *testing.T) {
	h := newHarness(t)
	w := h.do("GET", search+"&limit=1", "admin")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"nextAfterId":41`) {
		t.Fatalf("full page: %d %s", w.Code, w.Body)
	}
	h = newHarness(t)
	w = h.do("GET", search+"&limit=500", "admin")
	if w.Code != 200 || h.store.filters[0].Limit != 200 || strings.Contains(w.Body.String(), "nextAfterId") {
		t.Fatalf("limit not clamped or last page has a cursor: %+v %s", h.store.filters, w.Body)
	}
	h = newHarness(t)
	h.store.rows = nil
	if w = h.do("GET", search, "admin"); !strings.Contains(w.Body.String(), `"items":[]`) {
		t.Fatalf("empty answer: %s", w.Body)
	}
}

func TestBadRequestsAreRecordedAndReturnNothing(t *testing.T) {
	for name, c := range map[string]struct{ path, code, filter string }{
		"no filter":     {"/admin/v1/audit/events", "ONE_FILTER_REQUIRED", ""},
		"two filters":   {search + "&bookingId=b1", "ONE_FILTER_REQUIRED", ""},
		"one twice":     {search + "&showId=s2", "ONE_FILTER_REQUIRED", ""},
		"free text":     {"/admin/v1/audit/events?correlationId=someone%40example.com", "BAD_FILTER", "correlationId"},
		"empty value":   {"/admin/v1/audit/events?showId=", "BAD_FILTER", "showId"},
		"too long":      {"/admin/v1/audit/events?showId=" + strings.Repeat("a", 129), "BAD_FILTER", "showId"},
		"bad limit":     {search + "&limit=0", "BAD_PAGE", "showId"},
		"bad afterId":   {search + "&afterId=-1", "BAD_PAGE", "showId"},
		"broken query":  {search + "&x=%zz", "BAD_FILTER", ""},
		"timeline text": {"/admin/v1/audit/bookings/a%20b/timeline", "BAD_FILTER", "bookingId"},
	} {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t)
			w := h.do("GET", c.path, "admin")
			if w.Code != 400 || code(w) != c.code {
				t.Fatalf("%d %s", w.Code, w.Body)
			}
			if len(h.store.filters)+len(h.store.timelines) != 0 {
				t.Fatal("queried the trail")
			}
			if len(h.store.records) != 1 {
				t.Fatalf("records = %+v", h.store.records)
			}
			got := h.store.records[0].access
			if got.Result != "BAD_REQUEST" || got.Filter != c.filter || got.Rows != 0 {
				t.Fatalf("recorded %+v", got)
			}
			if c.code == "BAD_FILTER" && got.Value != "" {
				t.Fatalf("refused text was recorded: %q", got.Value)
			}
		})
	}
}

func TestNoResultsWithoutARecord(t *testing.T) {
	for _, path := range []string{search, timeline} {
		h := newHarness(t)
		h.store.recordErr = errors.New("audit db read-only")
		w := h.do("GET", path, "admin")
		if w.Code != 503 || code(w) != "AUDIT_UNAVAILABLE" || strings.Contains(w.Body.String(), "SECRET") ||
			strings.Contains(w.Body.String(), "items") {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body)
		}
	}
}

func TestFailedQueryIsRecorded(t *testing.T) {
	h := newHarness(t)
	h.store.queryErr = errors.New("boom SECRET")
	w := h.do("GET", search, "admin")
	if w.Code != 500 || strings.Contains(w.Body.String(), "SECRET") {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
	h.recorded(t, store.Access{Action: "SEARCH", Filter: "showId", Value: "s1", Limit: 50, Result: "ERROR"}, "admin")
}

// A caller that hangs up does not keep its attempt out of the trail.
func TestRecordOutlivesTheRequest(t *testing.T) {
	h := newHarness(t)
	ctx, cancel := context.WithCancel(context.Background())
	h.store.onRecord = cancel
	req := httptest.NewRequest("GET", search, nil).WithContext(ctx)
	req.Header.Set("Authorization", "Bearer "+h.token("x", "customer"))
	h.h.ServeHTTP(httptest.NewRecorder(), req)
	if len(h.store.records) != 1 {
		t.Fatalf("records = %+v", h.store.records)
	}
}

func TestTimeline(t *testing.T) {
	h := newHarness(t)
	w := h.do("GET", timeline, "admin")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"bookingId":"b1"`) || !strings.Contains(w.Body.String(), "SECRET-SHOW") {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
	if !slices.Equal(h.store.timelines, []string{"b1"}) {
		t.Fatalf("timelines = %v", h.store.timelines)
	}
	h.recorded(t, store.Access{Action: "TIMELINE", Filter: "bookingId", Value: "b1", Result: "OK", Rows: 1}, "admin")
}

func TestOnlyGet(t *testing.T) {
	for _, path := range []string{search, timeline} {
		h := newHarness(t)
		if w := h.do("POST", path, "admin"); w.Code != 405 {
			t.Fatalf("%s: %d", path, w.Code)
		}
	}
}

const recent = "/admin/v1/audit/recent?by="

// A recent list names what to search for, never a full customer id and never a payload.
func TestRecentListsAreMaskedAndRecorded(t *testing.T) {
	r := row("customer", customer,
		`{"actor":{"id":"`+customer+`","role":"customer"},"correlationId":"c1","payload":{"note":"SECRET"}}`)
	r.BookingID, r.ShowID, r.CorrelationID = "b1", "s1", "c1"
	for by, want := range map[string]string{
		"booking": `{"bookingId":"b1","showId":"s1"`, "show": `{"showId":"s1"`,
		"customer": `{"bookingId":"b1","showId":"s1","customer":"3f2a1c9e****"`, "request": `{"correlationId":"c1"`,
	} {
		h := newHarness(t)
		h.store.rows = []store.Row{r}
		w := h.do("GET", recent+by, "admin")
		body := w.Body.String()
		if w.Code != 200 || !strings.Contains(body, `{"items":[`+want) || !strings.Contains(body, `"type":"BookingCreated"`) {
			t.Fatalf("%s: %d %s", by, w.Code, body)
		}
		if strings.Contains(body, "444455556666") || strings.Contains(body, "SECRET") {
			t.Fatalf("%s leaks: %s", by, body)
		}
		if by != "customer" && strings.Contains(body, `"customer"`) {
			t.Fatalf("%s names a customer: %s", by, body)
		}
		if !slices.Equal(h.store.recents, []string{by + ":50"}) {
			t.Fatalf("%s: recents = %v", by, h.store.recents)
		}
		h.recorded(t, store.Access{Action: "RECENT", Filter: by, Limit: 50, Result: "OK", Rows: 1}, "admin")
	}
}

func TestRecentLimitAndRefusals(t *testing.T) {
	h := newHarness(t)
	if w := h.do("GET", recent+"booking&limit=500", "admin"); w.Code != 200 || h.store.recents[0] != "booking:200" {
		t.Fatalf("%d %v", w.Code, h.store.recents)
	}
	for path, code_ := range map[string]string{
		"/admin/v1/audit/recent": "BAD_FILTER", recent + "userId": "BAD_FILTER", recent + "booking&limit=0": "BAD_PAGE",
	} {
		h = newHarness(t)
		w := h.do("GET", path, "admin")
		if w.Code != 400 || code(w) != code_ || len(h.store.recents) != 0 || len(h.store.records) != 1 {
			t.Fatalf("%s: %d %s %+v", path, w.Code, w.Body, h.store.records)
		}
	}
	h = newHarness(t)
	if w := h.do("GET", recent+"booking", "support"); w.Code != 403 || len(h.store.recents) != 0 {
		t.Fatalf("%d %v", w.Code, h.store.recents)
	}
	h.recorded(t, store.Access{Action: "RECENT", Filter: "booking", Limit: 50, Result: "FORBIDDEN"}, "support")
	h = newHarness(t)
	h.store.recordErr = errors.New("read-only")
	if w := h.do("GET", recent+"booking", "admin"); w.Code != 503 || strings.Contains(w.Body.String(), "items") {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
}
