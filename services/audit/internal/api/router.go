package api

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"time"

	"seatflow/libs/events"
	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/services/audit/internal/store"
)

const (
	defaultLimit = 50
	maxLimit     = 200
	// Together below the server's write timeout.
	queryTimeout  = 8 * time.Second
	recordTimeout = 5 * time.Second
)

// Store is what the API needs of the audit trail.
type Store interface {
	Search(ctx context.Context, f store.Filter) ([]store.Row, error)
	Timeline(ctx context.Context, bookingID string) ([]store.Row, error)
	Recent(ctx context.Context, by string, limit int) ([]store.Row, error)
	Record(ctx context.Context, actor events.Actor, a store.Access) error
}

var (
	// filterNames is every search dimension there is.
	filterNames = []string{"bookingId", "showId", "userId", "correlationId", "customerOfBooking"}
	// recentNames is every recent list there is.
	recentNames = []string{"booking", "show", "customer", "request"}
	// Ids only, so that free text such as an e-mail address is never stored.
	filterValue = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)
)

// NewRouter serves the admin API. auth must authenticate without requiring a role: the role is checked
// here, so that a refusal is recorded too. grafanaURL, when set, gives every item trace and log links.
func NewRouter(st Store, auth func(http.Handler) http.Handler, log *slog.Logger, grafanaURL string) http.Handler {
	a := &router{store: st, log: log, grafanaURL: grafanaURL}
	mux := http.NewServeMux()
	mux.Handle("GET /admin/v1/audit/events", auth(http.HandlerFunc(a.search)))
	mux.Handle("GET /admin/v1/audit/recent", auth(http.HandlerFunc(a.recent)))
	mux.Handle("GET /admin/v1/audit/bookings/{bookingId}/timeline", auth(http.HandlerFunc(a.timeline)))
	logged := httpx.Middleware(log)(mux)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		logged.ServeHTTP(w, r)
	})
}

type router struct {
	store      Store
	log        *slog.Logger
	grafanaURL string
}

// refusal is a request that is answered without results.
type refusal struct {
	status        int
	code, message string
}

func (a *router) search(w http.ResponseWriter, r *http.Request) {
	access := store.Access{Action: "SEARCH"}
	filter := store.Filter{Limit: defaultLimit}
	bad := parseSearch(r, &access, &filter)
	a.answer(w, r, access, bad, func(ctx context.Context) (int, any, error) {
		rows, err := a.store.Search(ctx, filter)
		if err != nil {
			return 0, nil, err
		}
		body := struct {
			Items       []Item `json:"items"`
			NextAfterID int64  `json:"nextAfterId,omitempty"` // only when there may be more
		}{Items: withLinks(a.grafanaURL, MaskAll(rows))}
		if len(rows) > 0 && len(rows) == filter.Limit {
			body.NextAfterID = rows[len(rows)-1].ID
		}
		return len(rows), body, nil
	})
}

func (a *router) timeline(w http.ResponseWriter, r *http.Request) {
	access := store.Access{Action: "TIMELINE", Filter: "bookingId"}
	var bad *refusal
	bookingID := r.PathValue("bookingId")
	if filterValue.MatchString(bookingID) {
		access.Value = bookingID
	} else {
		bad = badFilter
	}
	a.answer(w, r, access, bad, func(ctx context.Context) (int, any, error) {
		rows, err := a.store.Timeline(ctx, bookingID)
		if err != nil {
			return 0, nil, err
		}
		return len(rows), struct {
			BookingID string `json:"bookingId"`
			Items     []Item `json:"items"`
		}{bookingID, withLinks(a.grafanaURL, MaskAll(rows))}, nil
	})
}

// recent lists what there is to look at, so that nobody has to know an id first.
func (a *router) recent(w http.ResponseWriter, r *http.Request) {
	access := store.Access{Action: "RECENT"}
	limit := defaultLimit
	bad := parseRecent(r, &access, &limit)
	a.answer(w, r, access, bad, func(ctx context.Context) (int, any, error) {
		rows, err := a.store.Recent(ctx, access.Filter, limit)
		if err != nil {
			return 0, nil, err
		}
		return len(rows), struct {
			Items []Activity `json:"items"`
		}{Activities(access.Filter, rows)}, nil
	})
}

// parseRecent reads which list is asked for and how long.
func parseRecent(r *http.Request, access *store.Access, limit *int) *refusal {
	access.Limit = *limit
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(q["by"]) != 1 || !slices.Contains(recentNames, q.Get("by")) {
		return &refusal{http.StatusBadRequest, "BAD_FILTER", "by is booking, show, customer or request"}
	}
	access.Filter = q.Get("by")
	if s := q.Get("limit"); s != "" {
		n, err := strconv.Atoi(s)
		if err != nil || n < 1 {
			return badPage
		}
		*limit = min(n, maxLimit)
		access.Limit = *limit
	}
	return nil
}

var (
	badFilter = &refusal{http.StatusBadRequest, "BAD_FILTER", "a filter is 1 to 128 letters, digits, '.', '_' or '-'"}
	badPage   = &refusal{http.StatusBadRequest, "BAD_PAGE", "limit must be a positive integer, afterId not negative"}
	oneFilter = &refusal{http.StatusBadRequest, "ONE_FILTER_REQUIRED",
		"give exactly one of bookingId, showId, userId, correlationId, customerOfBooking"}
)

// parseSearch fills in what is recorded and what is queried.
func parseSearch(r *http.Request, access *store.Access, f *store.Filter) *refusal {
	access.Limit = f.Limit
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		return badFilter
	}
	given := 0
	for _, name := range filterNames {
		if len(q[name]) > 0 {
			given += len(q[name])
			access.Filter = name
		}
	}
	if given != 1 {
		access.Filter = ""
		return oneFilter
	}
	value := q.Get(access.Filter)
	if !filterValue.MatchString(value) {
		return badFilter
	}
	access.Value = value
	switch access.Filter {
	case "bookingId":
		f.BookingID = value
	case "showId":
		f.ShowID = value
	case "userId":
		f.UserID = value
	case "correlationId":
		f.CorrelationID = value
	case "customerOfBooking":
		f.CustomerOfBooking = value
	}
	if s := q.Get("limit"); s != "" {
		n, err := strconv.Atoi(s)
		if err != nil || n < 1 {
			return badPage
		}
		f.Limit = min(n, maxLimit)
		access.Limit = f.Limit
	}
	if s := q.Get("afterId"); s != "" {
		n, err := strconv.ParseInt(s, 10, 64)
		if err != nil || n < 0 {
			return badPage
		}
		f.AfterID, access.AfterID = n, n
	}
	return nil
}

// actorOf names the caller in the trail.
func actorOf(u authn.User) events.Actor {
	for _, role := range []string{"admin", "support", "customer"} {
		if u.HasRole(role) {
			return events.Actor{ID: u.ID, Role: role}
		}
	}
	return events.Actor{ID: u.ID, Role: "system"}
}

// answer checks the role, runs the query and records the request. Results are written only after the
// record committed; a refusal is given whether or not it could be recorded.
func (a *router) answer(w http.ResponseWriter, r *http.Request, access store.Access, bad *refusal,
	query func(context.Context) (rows int, body any, err error)) {
	user, ok := authn.UserFrom(r.Context())
	if !ok { // the router was wired without authentication
		httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "missing bearer token", nil)
		return
	}
	var (
		body     any
		queryErr error
	)
	switch {
	case !user.HasRole("admin"):
		access.Result, bad = "FORBIDDEN", &refusal{http.StatusForbidden, "FORBIDDEN", "insufficient role"}
	case bad != nil:
		access.Result = "BAD_REQUEST"
	default:
		ctx, cancel := context.WithTimeout(r.Context(), queryTimeout)
		access.Rows, body, queryErr = query(ctx)
		cancel()
		access.Result = "OK"
		if queryErr != nil {
			access.Result, access.Rows = "ERROR", 0
			a.log.Error("audit query failed", "action", access.Action, "error", queryErr.Error())
		}
	}

	// A caller that hangs up must not keep the attempt out of the trail.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), recordTimeout)
	recordErr := a.store.Record(ctx, actorOf(user), access)
	cancel()
	a.log.Info("audit access", "caller", user.ID, "action", access.Action, "filter", access.Filter,
		"result", access.Result, "rows", access.Rows, "recorded", recordErr == nil)
	if recordErr != nil {
		a.log.Error("audit access could not be recorded", "action", access.Action, "error", recordErr.Error())
	}

	switch {
	case bad != nil:
		httpx.WriteError(w, bad.status, bad.code, bad.message, nil)
	case queryErr != nil:
		httpx.WriteError(w, http.StatusInternalServerError, "INTERNAL", "internal error", nil)
	case recordErr != nil: // fail closed: unrecorded results are not returned
		httpx.WriteError(w, http.StatusServiceUnavailable, "AUDIT_UNAVAILABLE", "the search could not be recorded", nil)
	default:
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(body)
	}
}
