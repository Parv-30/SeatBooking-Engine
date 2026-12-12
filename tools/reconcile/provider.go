package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// The provider (Ledger) is read only through its merchant report API (RFC 0002
// sections 9.2 and 13). Every failure to read it completely is an error: a short
// or doubtful answer must never be reported as clean. Errors name the path and
// status only, never the API key or a response body.

// LedgerTxn is one posting of GET /v1/reports/transactions. Reference is the
// booking id of a CHARGE and "refund:{bookingId}" of a REFUND.
type LedgerTxn struct {
	ID          string    `json:"ledgerTransactionId"`
	Type        string    `json:"type"`
	Reference   string    `json:"reference"`
	AmountMinor int64     `json:"amountMinor"`
	Currency    string    `json:"currency"`
	CreatedAt   time.Time `json:"createdAt"`
}

// Integrity is GET /v1/reports/integrity. The counts are pointers because the
// provider leaves them out when unknown, and unknown is not zero.
type Integrity struct {
	Status                      string `json:"status"`
	EntriesImbalanceCount       *int64 `json:"entriesImbalanceCount"`
	AccountBalanceMismatchCount *int64 `json:"accountBalanceMismatchCount"`
	CurrencyMismatchCount       *int64 `json:"currencyMismatchCount"`
	DeadWebhookCount            *int64 `json:"deadWebhookCount"`
	OverdueObjectCount          *int64 `json:"overdueObjectCount"`
}

const (
	TxnCharge = "CHARGE"
	TxnRefund = "REFUND"

	integrityCompleted = "COMPLETED"

	pageSize     = 500
	maxPages     = 100_000
	maxBodyBytes = 16 << 20
	// attempts of GET integrity?fresh=true while the provider answers 429 RECONCILIATION_RUNNING
	busyAttempts = 6
	busyMaxWait  = 30 * time.Second
)

type providerClient struct {
	base, key string
	http      *http.Client
	busyWait  time.Duration // first back-off after a 429; doubled each time
}

func newProviderClient(base, key string) *providerClient {
	return &providerClient{
		base: strings.TrimRight(base, "/"),
		key:  key,
		http: &http.Client{
			Timeout: 90 * time.Second, // a fresh integrity run scans the whole ledger
			// the key goes to the configured provider and nowhere else
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
		busyWait: 2 * time.Second,
	}
}

var errBusy = errors.New("HTTP 429 (another reconciliation run is in progress)")

func (c *providerClient) get(ctx context.Context, path string, query url.Values, into any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.base+path+"?"+query.Encode(), nil)
	if err != nil {
		return fmt.Errorf("provider %s: bad PROVIDER_API_URL", path)
	}
	req.Header.Set("Authorization", "Bearer "+c.key)
	res, err := c.http.Do(req)
	if err != nil {
		return fmt.Errorf("provider %s: %w", path, err)
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusTooManyRequests {
		return fmt.Errorf("provider %s: %w", path, errBusy)
	}
	if res.StatusCode != http.StatusOK {
		return fmt.Errorf("provider %s: HTTP %d", path, res.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, maxBodyBytes+1))
	if err != nil {
		return fmt.Errorf("provider %s: read body: %w", path, err)
	}
	if len(body) > maxBodyBytes {
		return fmt.Errorf("provider %s: answer larger than %d bytes", path, maxBodyBytes)
	}
	if err := json.Unmarshal(body, into); err != nil {
		return fmt.Errorf("provider %s: unreadable answer", path)
	}
	return nil
}

// Transactions pages through every posting of the merchant.
func (c *providerClient) Transactions(ctx context.Context) ([]LedgerTxn, error) {
	const path = "/v1/reports/transactions"
	var out []LedgerTxn
	seen := map[string]bool{}
	after := ""
	for page := 0; page < maxPages; page++ {
		q := url.Values{"limit": {fmt.Sprint(pageSize)}}
		if after != "" {
			q.Set("after", after)
		}
		var p struct {
			Items *[]LedgerTxn `json:"items"`
			Next  string       `json:"next"`
		}
		if err := c.get(ctx, path, q, &p); err != nil {
			return nil, err
		}
		if p.Items == nil {
			return nil, fmt.Errorf("provider %s: answer without items", path)
		}
		for _, t := range *p.Items {
			if t.ID == "" || t.Reference == "" || t.Currency == "" || t.AmountMinor <= 0 || t.CreatedAt.IsZero() ||
				(t.Type != TxnCharge && t.Type != TxnRefund) {
				return nil, fmt.Errorf("provider %s: posting %q is incomplete or of an unknown type", path, safe(t.ID))
			}
		}
		out = append(out, *p.Items...)
		if p.Next == "" {
			return out, nil // the last page carries no cursor
		}
		if seen[p.Next] || len(*p.Items) == 0 {
			return nil, fmt.Errorf("provider %s: the cursor does not advance", path)
		}
		seen[p.Next] = true
		after = p.Next
	}
	return nil, fmt.Errorf("provider %s: more than %d pages", path, maxPages)
}

// Integrity runs the provider's ledger reconciliation and returns it. Only a
// COMPLETED run with every count present is a result: a RUNNING or FAILED one
// says nothing about the ledger.
func (c *providerClient) Integrity(ctx context.Context) (Integrity, error) {
	const path = "/v1/reports/integrity"
	wait := c.busyWait
	for attempt := 1; ; attempt++ {
		var r Integrity
		err := c.get(ctx, path, url.Values{"fresh": {"true"}}, &r)
		if errors.Is(err, errBusy) && attempt < busyAttempts {
			select {
			case <-ctx.Done():
				return Integrity{}, fmt.Errorf("provider %s: %w", path, ctx.Err())
			case <-time.After(wait):
			}
			wait = min(2*wait, busyMaxWait)
			continue
		}
		if err != nil {
			return Integrity{}, err
		}
		if r.Status != integrityCompleted {
			return Integrity{}, fmt.Errorf("provider %s: run status %q, not %s", path, safe(r.Status), integrityCompleted)
		}
		if r.EntriesImbalanceCount == nil || r.AccountBalanceMismatchCount == nil || r.CurrencyMismatchCount == nil ||
			r.DeadWebhookCount == nil || r.OverdueObjectCount == nil {
			return Integrity{}, fmt.Errorf("provider %s: a count is missing", path)
		}
		return r, nil
	}
}
