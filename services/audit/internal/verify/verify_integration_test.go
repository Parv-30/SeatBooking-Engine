//go:build integration

package verify_test

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/chain"
	"seatflow/services/audit/internal/db/dbtest"
	"seatflow/services/audit/internal/store"
	"seatflow/services/audit/internal/verify"
)

type fixture struct {
	t     *testing.T
	ctx   context.Context
	pool  *pgxpool.Pool // acts as audit_app
	store *store.Store
	path  string
	pub   ed25519.PublicKey
	priv  ed25519.PrivateKey
}

func setup(t *testing.T) fixture {
	t.Helper()
	pool := dbtest.Pool(t)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	t.Cleanup(cancel)
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return fixture{t: t, ctx: ctx, pool: pool, store: store.New(pool),
		path: filepath.Join(t.TempDir(), "checkpoints.jsonl"), pub: pub, priv: priv}
}

// add receives one booking event per sequence number for the booking agg.
func (f fixture) add(agg string, seqs ...int64) {
	f.t.Helper()
	for _, seq := range seqs {
		payload, _ := json.Marshal(map[string]string{"bookingId": agg})
		raw, _ := json.Marshal(events.Envelope{
			EventID: uuid.NewString(), Type: "BookingCreated", Version: 1, Producer: "booking",
			OccurredAt: time.Now(), AggregateID: agg, AggregateSeq: seq,
			Actor: events.Actor{ID: "u1", Role: "customer"}, CorrelationID: "c1", CausationID: "c1", TraceID: "t1",
			Payload: payload,
		})
		if _, err := f.store.Receive(f.ctx, "audit-service", "booking.events", raw); err != nil {
			f.t.Fatalf("receive: %v", err)
		}
	}
}

// tamper runs sql as the admin who owns the tables, which audit_app cannot.
func (f fixture) tamper(sql string, args ...any) {
	f.t.Helper()
	err := pgx.BeginFunc(f.ctx, f.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(f.ctx, "SET LOCAL ROLE NONE"); err != nil {
			return err
		}
		tag, err := tx.Exec(f.ctx, sql, args...)
		if err == nil && tag.RowsAffected() == 0 {
			f.t.Fatalf("tampering touched no row: %s", sql)
		}
		return err
	})
	if err != nil {
		f.t.Fatalf("tamper: %v", err)
	}
}

func (f fixture) checkpoint() int {
	f.t.Helper()
	n, err := verify.WriteCheckpoint(f.ctx, f.pool, f.path, f.priv)
	if err != nil {
		f.t.Fatalf("checkpoint: %v", err)
	}
	return n
}

func (f fixture) chains(want ...verify.Break) {
	f.t.Helper()
	got, err := verify.Chains(f.ctx, f.pool)
	if err != nil {
		f.t.Fatalf("chains: %v", err)
	}
	if !slices.Equal(got, want) {
		f.t.Fatalf("Chains: got %+v want %+v", got, want)
	}
}

func (f fixture) all(want ...verify.Break) {
	f.t.Helper()
	got, err := verify.All(f.ctx, f.pool, f.path, f.pub)
	if err != nil {
		f.t.Fatalf("all: %v", err)
	}
	if !slices.Equal(got, want) {
		f.t.Fatalf("All: got %+v want %+v", got, want)
	}
}

func b1(index int64, reason string) verify.Break {
	return verify.Break{Producer: "booking", AggregateID: "b1", ChainIndex: index, Reason: reason}
}

// twoChains is b1 with three events and b2 with two, checkpointed.
func twoChains(t *testing.T) fixture {
	t.Helper()
	f := setup(t)
	f.add("b1", 1, 2, 3)
	f.add("b2", 1, 2)
	if n := f.checkpoint(); n != 2 {
		t.Fatalf("checkpoint listed %d heads", n)
	}
	return f
}

const inRow = " WHERE aggregate_id = 'b1' AND chain_index = "

func TestClean(t *testing.T) {
	f := twoChains(t)
	f.chains()
	f.all()
}

func TestEditedPayload(t *testing.T) {
	f := twoChains(t)
	f.tamper("UPDATE audit_event SET canonical_payload = replace(canonical_payload,'b1','b2')" + inRow + "2")
	f.chains(b1(2, "HASH"))
	f.all(b1(2, "HASH"))
}

// Every column that is not part of the hash but can be derived is checked against what is.
func TestEditedColumn(t *testing.T) {
	for _, set := range []string{
		"booking_id = 'other'", "booking_id = NULL", "show_id = 's9'", "user_id = 'u2'", "payment_id = 'p9'",
		"refund_id = 'r9'", "hold_id = 'h9'", "actor_role = 'admin'", "correlation_id = 'c9'", "trace_id = 't9'",
		"event_type = 'BookingFailed'", "event_id = gen_random_uuid()", "event_id = NULL",
		"sequence_number = 9, sequence_to = 9", "sequence_to = 9", "occurred_at = occurred_at - interval '1 hour'",
	} {
		t.Run(set, func(t *testing.T) {
			f := twoChains(t)
			f.tamper("UPDATE audit_event SET " + set + inRow + "3")
			f.chains(b1(3, "COLUMN"))
		})
	}
}

func TestMovedRowsAreCaught(t *testing.T) {
	f := twoChains(t)
	f.tamper("UPDATE audit_event SET aggregate_id = 'b9' WHERE aggregate_id = 'b1'")
	f.chains(verify.Break{Producer: "booking", AggregateID: "b9", ChainIndex: 1, Reason: "COLUMN"})
}

func TestEditedKind(t *testing.T) {
	for set, reason := range map[string]string{"'CONFLICT'": "SEQUENCE", "'LATE'": "SEQUENCE", "'GAP'": "COLUMN"} {
		t.Run(set, func(t *testing.T) {
			f := twoChains(t)
			f.tamper("UPDATE audit_event SET kind = " + set + inRow + "3")
			f.chains(b1(3, reason))
		})
	}
}

// gapChain is GAP 1..1, EVENT 2, LATE 1, CONFLICT 2.
func gapChain(t *testing.T) fixture {
	t.Helper()
	f := setup(t)
	f.add("b1", 2)
	if _, _, err := f.store.SweepGaps(f.ctx, 0); err != nil {
		t.Fatal(err)
	}
	f.add("b1", 1, 2)
	var kinds string
	if err := f.pool.QueryRow(f.ctx, `SELECT string_agg(kind, ' ' ORDER BY chain_index) FROM audit_event`).Scan(&kinds); err != nil {
		t.Fatal(err)
	}
	if kinds != "GAP EVENT LATE CONFLICT" {
		t.Fatalf("fixture is %q", kinds)
	}
	return f
}

func TestGapAndLateRowsVerify(t *testing.T) {
	f := gapChain(t)
	f.checkpoint()
	f.chains()
	f.all()
}

func TestEditedGapAndLateRows(t *testing.T) {
	for _, c := range []struct {
		set    string
		index  int64
		reason string
	}{
		{"booking_id = 'b1'", 1, "COLUMN"}, // a GAP row slipped into a timeline
		{"event_id = gen_random_uuid()", 1, "COLUMN"},
		{"event_type = 'BookingCreated'", 1, "COLUMN"},
		{"sequence_to = 5", 1, "COLUMN"},
		{"kind = 'EVENT'", 1, "COLUMN"},
		{"kind = 'CONFLICT'", 3, "SEQUENCE"}, // a late event passed off as a conflict
		{"kind = 'LATE'", 4, "SEQUENCE"},
	} {
		t.Run(c.set, func(t *testing.T) {
			f := gapChain(t)
			f.tamper("UPDATE audit_event SET "+c.set+inRow+"$1", c.index)
			f.chains(b1(c.index, c.reason))
		})
	}
}

func TestDeletedMiddleRow(t *testing.T) {
	f := twoChains(t)
	f.tamper("DELETE FROM audit_event" + inRow + "2")
	f.chains(b1(3, "INDEX"))
	f.all(b1(3, "INDEX"))
}

func TestRelinkedRow(t *testing.T) {
	f := twoChains(t)
	f.tamper("UPDATE audit_event SET previous_hash = repeat('1', 64)" + inRow + "2")
	f.chains(b1(2, "LINK"))
}

// rehash edits row 2 of b1 and recomputes every hash from there on, so the chain is consistent again.
func (f fixture) rehash() {
	f.t.Helper()
	var prev, canon string
	if err := f.pool.QueryRow(f.ctx, "SELECT previous_hash FROM audit_event"+inRow+"2").Scan(&prev); err != nil {
		f.t.Fatal(err)
	}
	for i := 2; i <= 3; i++ {
		if err := f.pool.QueryRow(f.ctx, "SELECT canonical_payload FROM audit_event"+inRow+"$1", i).Scan(&canon); err != nil {
			f.t.Fatal(err)
		}
		if i == 2 {
			canon = strings.Replace(canon, `"causationId":"c1"`, `"causationId":"forged"`, 1)
		}
		hash := chain.Hash(prev, []byte(canon))
		f.tamper("UPDATE audit_event SET canonical_payload = $1, previous_hash = $2, event_hash = $3"+inRow+"$4",
			canon, prev, hash, i)
		prev = hash
	}
}

func TestRewrittenChain(t *testing.T) {
	f := twoChains(t)
	f.rehash()
	f.chains()
	f.all(b1(3, "CHECKPOINT"))
}

// A later checkpoint signs the forged head, but the earlier one still disagrees.
func TestRewrittenChainAfterAnotherCheckpoint(t *testing.T) {
	f := twoChains(t)
	f.rehash()
	if n := f.checkpoint(); n != 1 {
		t.Fatalf("second checkpoint listed %d heads", n)
	}
	f.all(b1(3, "CHECKPOINT"))
}

func TestTruncatedTail(t *testing.T) {
	f := twoChains(t)
	f.tamper("DELETE FROM audit_event" + inRow + "3")
	f.chains()
	f.all(b1(3, "CHECKPOINT"))
}

func TestDroppedChain(t *testing.T) {
	f := twoChains(t)
	f.tamper("DELETE FROM audit_event WHERE aggregate_id = 'b1'")
	f.chains()
	f.all(b1(3, "CHECKPOINT"))
}

func (f fixture) editFile(edit func(lines []string) []string) {
	f.t.Helper()
	raw, err := os.ReadFile(f.path)
	if err != nil {
		f.t.Fatal(err)
	}
	lines := edit(strings.Split(strings.TrimSuffix(string(raw), "\n"), "\n"))
	if err := os.WriteFile(f.path, []byte(strings.Join(lines, "\n")+"\n"), 0o600); err != nil {
		f.t.Fatal(err)
	}
}

func fileBreak(line int64, reason string) verify.Break {
	return verify.Break{AggregateID: "checkpoint file", ChainIndex: line, Reason: reason}
}

func TestEditedCheckpointFile(t *testing.T) {
	f := twoChains(t)
	f.editFile(func(lines []string) []string {
		lines[0] = strings.Replace(lines[0], `"hash":"`, `"hash":"0`, 1)
		return lines
	})
	f.all(fileBreak(1, "SIGNATURE"))
}

func TestRemovedCheckpointLine(t *testing.T) {
	f := setup(t)
	for seq := int64(1); seq <= 3; seq++ {
		f.add("b1", seq)
		f.checkpoint()
	}
	f.all()
	f.editFile(func(lines []string) []string { return slices.Delete(lines, 1, 2) })
	f.all(fileBreak(2, "SEQUENCE"))
}

func TestNothingMovedWritesNothing(t *testing.T) {
	f := twoChains(t)
	before, _ := os.ReadFile(f.path)
	if n := f.checkpoint(); n != 0 {
		t.Fatalf("listed %d heads", n)
	}
	after, _ := os.ReadFile(f.path)
	if string(before) != string(after) {
		t.Fatal("file changed")
	}
}
