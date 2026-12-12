//go:build integration

package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
)

// The money checks run against a throw-away Postgres of their own (needs
// Docker): the real init script creates the roles, and the real seat, booking and
// payment migrations build the schemas. The Compose stack is not touched.

const itPassword = "it-only-password"

type itDB struct{ port string }

func (d itDB) url(user string) string {
	return "postgres://" + user + ":" + itPassword + "@127.0.0.1:" + d.port + "/seatflow"
}

func docker(t *testing.T, args ...string) string {
	t.Helper()
	out, err := exec.Command("docker", args...).CombinedOutput()
	if err != nil {
		t.Fatalf("docker %s: %v: %s", args[0], err, out)
	}
	return strings.TrimSpace(string(out))
}

func (d itDB) exec(t *testing.T, user, sql string, args ...any) {
	t.Helper()
	if err := d.try(user, sql, args...); err != nil {
		t.Fatalf("%s: %s: %v", user, sql, err)
	}
}

func (d itDB) try(user, sql string, args ...any) error {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	conn, err := pgx.Connect(ctx, d.url(user))
	if err != nil {
		return err
	}
	defer conn.Close(ctx)
	_, err = conn.Exec(ctx, sql, args...)
	return err
}

// migrations lists a directory's SQL files in version order (V10 after V9).
func migrations(t *testing.T, pattern string) []string {
	t.Helper()
	files, _ := filepath.Glob(pattern)
	if len(files) == 0 {
		t.Fatalf("no migrations at %s", pattern)
	}
	number := regexp.MustCompile(`^V?(\d+)`)
	version := func(f string) int {
		m := number.FindStringSubmatch(filepath.Base(f))
		if m == nil {
			t.Fatalf("unnumbered migration %s", f)
		}
		n, _ := strconv.Atoi(m[1])
		return n
	}
	sort.Slice(files, func(i, j int) bool { return version(files[i]) < version(files[j]) })
	return files
}

func startPostgres(t *testing.T) itDB {
	t.Helper()
	b := make([]byte, 5)
	_, _ = rand.Read(b)
	name := "reconcile-it-" + hex.EncodeToString(b)
	args := []string{"create", "--name", name, "-p", "127.0.0.1::5432",
		"-e", "POSTGRES_USER=seatflow_admin", "-e", "POSTGRES_DB=seatflow", "-e", "POSTGRES_PASSWORD=" + itPassword,
		"-e", "KEYCLOAK_DB_PASSWORD=" + itPassword, "-e", "RECONCILE_DB_PASSWORD=" + itPassword}
	for _, svc := range []string{"SEAT", "BOOKING", "PAYMENT", "CATALOG", "AUDIT", "NOTIFICATION"} {
		args = append(args, "-e", svc+"_OWNER_PASSWORD="+itPassword, "-e", svc+"_APP_PASSWORD="+itPassword)
	}
	docker(t, append(args, "postgres:16.4")...)
	t.Cleanup(func() { _ = exec.Command("docker", "rm", "-f", "-v", name).Run() })
	docker(t, "cp", "../../deploy/compose/postgres/init/01-roles-and-schemas.sh",
		name+":/docker-entrypoint-initdb.d/01-roles-and-schemas.sh")
	docker(t, "start", name)
	mapping := docker(t, "port", name, "5432/tcp")
	d := itDB{port: mapping[strings.LastIndex(mapping, ":")+1:]}

	// the server listens on TCP only once the init script has finished
	deadline := time.Now().Add(90 * time.Second)
	for d.try("seatflow_admin", "SELECT 1") != nil {
		if time.Now().After(deadline) {
			t.Fatalf("postgres did not come up:\n%s", docker(t, "logs", "--tail", "30", name))
		}
		time.Sleep(time.Second)
	}

	apply := func(owner, pattern string, flyway bool) {
		if flyway { // V2 revokes on the history table Flyway creates first
			d.exec(t, owner, "CREATE TABLE flyway_schema_history (installed_rank int)")
		}
		for _, f := range migrations(t, pattern) {
			sql, err := os.ReadFile(f)
			if err != nil {
				t.Fatal(err)
			}
			d.exec(t, owner, string(sql))
		}
	}
	apply("seat_owner", "../../services/seat/migrations/*.sql", false)
	apply("booking_owner", "../../services/booking/src/main/resources/db/migration/V*.sql", true)
	apply("payment_owner", "../../services/payment/src/main/resources/db/migration/V*.sql", true)
	return d
}

func seedConfirmed(t *testing.T, d itDB, booking, seat, payment string) {
	t.Helper()
	d.exec(t, "booking_app", `INSERT INTO booking (booking_id, user_id, contact_name, contact_email, show_id, show_version,
		show_starts_at, venue_tz, amount_paise, currency, hold_id, fencing_generation, fencing_counter, status,
		reserve_deadline, reserved_until, payment_settled_at, payment_id, refund_policy_snapshot, idempotency_key,
		request_hash, correlation_id, trace_id)
		VALUES ($1::uuid, 'u1', 'Pii Person', 'pii@example.com', 's1', 1, now() + interval '3 days', 'UTC', 45000, 'INR', 'h', 1, 1,
		'CONFIRMED', now(), now() + interval '5 minutes', now(), $2, '[{"percent":90}]', $1::uuid::text, repeat('a', 64), 'c', 't')`,
		booking, payment)
	d.exec(t, "booking_app", `INSERT INTO booking_seat (booking_id, seat_id, price_paise, tier) VALUES ($1, $2, 45000, 'A')`, booking, seat)
	d.exec(t, "booking_app", `INSERT INTO ticket (ticket_id, booking_id, show_id, seat_id, status)
		VALUES (gen_random_uuid(), $1, 's1', $2, 'UNUSED')`, booking, seat)
	d.exec(t, "booking_app", `INSERT INTO saga_state (booking_id, saga, step, status) VALUES ($1, 'CHECKOUT', 'CONFIRM_SEATS', 'DONE')`, booking)
	d.exec(t, "seat_app", `INSERT INTO seat_booking VALUES ('s1', $1, $2, 1, 'CONFIRMED', 'infinity')`, seat, booking)
	d.exec(t, "payment_app", `INSERT INTO payment (payment_id, booking_id, user_id, card_token, amount_paise, pay_by, status,
		correlation_id, trace_id) VALUES ($1, $2, 'u1', 'tok_secret', 45000, now(), 'SETTLED', 'c', 't')`, payment, booking)
}

func TestMoneyAgainstRealSchemas(t *testing.T) {
	d := startPostgres(t)
	postings := []string{}
	ledger := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/reports/integrity" {
			fmt.Fprint(w, healthy)
			return
		}
		fmt.Fprintf(w, `{"items":[%s]}`, strings.Join(postings, ","))
	}))
	defer ledger.Close()
	reconcile := func() (int, string) {
		var out, errOut bytes.Buffer
		code := runMoney(moneyConfig{dbURL: d.url("reconcile_ro"), providerURL: ledger.URL, providerKey: testKey}, &out, &errOut)
		all := out.String() + errOut.String()
		for _, secret := range []string{"pii@example.com", "Pii Person", "tok_secret", testKey, itPassword} {
			if strings.Contains(all, secret) {
				t.Fatalf("output leaks %q:\n%s", secret, all)
			}
		}
		return code, all
	}

	if code, out := reconcile(); code != 0 || !strings.Contains(out, "RECONCILE OK: 0 discrepancies") {
		t.Fatalf("empty stack: exit %d\n%s", code, out)
	}

	const booking, payment = "b0000000-0000-4000-8000-000000000001", "a0000000-0000-4000-8000-000000000001"
	seedConfirmed(t, d, booking, "A1", payment)
	postings = append(postings, `{"ledgerTransactionId":"7e000000-0000-4000-8000-000000000001","type":"CHARGE","reference":"`+
		booking+`","amountMinor":45000,"currency":"INR","createdAt":"2026-01-01T00:00:00Z"}`)
	if code, out := reconcile(); code != 0 {
		t.Fatalf("consistent booking: exit %d\n%s", code, out)
	}

	// a posting newer than the database snapshot: not a discrepancy, but never "OK" either
	postings = append(postings, `{"ledgerTransactionId":"7e000000-0000-4000-8000-000000000009","type":"CHARGE",`+
		`"reference":"b0000000-0000-4000-8000-000000000009","amountMinor":1,"currency":"INR","createdAt":"2099-01-01T00:00:00Z"}`)
	if code, out := reconcile(); code != 2 || strings.Contains(out, "RECONCILE OK") || strings.Contains(out, "RECONCILE FAILED") {
		t.Fatalf("traffic not drained: exit %d\n%s", code, out)
	}
	postings = postings[:len(postings)-1]

	// the rows the newer checks read: pay_by and reserve_deadline
	d.exec(t, "payment_app", `INSERT INTO payment (payment_id, booking_id, user_id, amount_paise, pay_by, status,
		correlation_id, trace_id) VALUES (gen_random_uuid(), 'b0000000-0000-4000-8000-000000000007', 'u1', 1,
		now() - interval '2 hours', 'INITIATED', 'c', 't')`)
	if code, out := reconcile(); code != 1 || !strings.Contains(out, "K8 b0000000-0000-4000-8000-000000000007") {
		t.Fatalf("stuck payment: exit %d\n%s", code, out)
	}
	d.exec(t, "payment_app", `DELETE FROM payment WHERE status = 'INITIATED'`)

	// one bad row per query the loader makes
	d.exec(t, "seat_app", `INSERT INTO seat_booking VALUES ('s1', 'Z9', 'nobody', 2, 'CONFIRMED', 'infinity')`)                    // K2
	d.exec(t, "seat_app", `INSERT INTO seat_booking VALUES ('s1', 'Z8', 'gone', 3, 'PENDING_PAYMENT', now() - interval '1 hour')`) // K8
	d.exec(t, "booking_app", `UPDATE ticket SET status = 'VOID'`)
	d.exec(t, "booking_app", `UPDATE booking SET status = 'CANCELLED', cancellation = '{"refundPaise": 33750}'`) // K6
	d.exec(t, "booking_app", `UPDATE saga_state SET status = 'STUCK'`)                                           // K8
	d.exec(t, "booking_app", `INSERT INTO ticket (ticket_id, booking_id, show_id, seat_id, status)
		VALUES (gen_random_uuid(), $1, 's1', 'A2', 'UNUSED')`, booking) // K7
	d.exec(t, "payment_app", `INSERT INTO webhook_quarantine (reason, raw_body) VALUES ('UNHANDLED', 'pii@example.com')`) // K10
	d.exec(t, "payment_app", `UPDATE payment SET escalated_at = now(), escalation_reason = 'PROVIDER_ATTENTION'`)         // K10
	code, out := reconcile()
	if code != 1 {
		t.Fatalf("bad rows: exit %d\n%s", code, out)
	}
	for _, want := range []string{"K2 s1/A1", "K2 s1/Z9", "K6 " + booking, "K7 " + booking, "K8 " + booking, "K8 s1/Z8",
		"K10 quarantine/1", "K10 " + booking, "RECONCILE FAILED: 8 discrepancies"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in:\n%s", want, out)
		}
	}

	// an escalated refund row satisfies K6 and is listed by K10
	d.exec(t, "payment_app", `INSERT INTO refund (refund_id, payment_id, booking_id, reference, amount_paise, trigger, status,
		escalation_reason) VALUES (gen_random_uuid(), $1, $2::uuid, 'refund:' || $2::uuid::text, 33750, 'CUSTOMER', 'FAILED_ESCALATED',
		'REJECTED_CAP')`, payment, booking)
	if code, out = reconcile(); code != 1 || strings.Contains(out, "K6 "+booking) || !strings.Contains(out, "FAILED_ESCALATED (REJECTED_CAP)") {
		t.Fatalf("escalated refund: exit %d\n%s", code, out)
	}

	t.Run("the role can only read", func(t *testing.T) {
		for _, sql := range []string{
			`DELETE FROM seat.seat_booking`, `UPDATE booking.booking SET status = 'CONFIRMED'`,
			`INSERT INTO payment.booking_flag VALUES (gen_random_uuid(), 'x', gen_random_uuid())`,
			`SET default_transaction_read_only = off; DELETE FROM payment.refund`,
			`CREATE TABLE booking.t (i int)`, `SELECT * FROM notification.outbox`,
		} {
			if err := d.try("reconcile_ro", sql); err == nil {
				t.Errorf("reconcile_ro ran %q", sql)
			}
		}
	})

	t.Run("a schema it cannot read is exit 2", func(t *testing.T) {
		d.exec(t, "seatflow_admin", `REVOKE SELECT ON payment.refund FROM reconcile_ro`)
		if code, out := reconcile(); code != 2 || strings.Contains(out, "RECONCILE OK") {
			t.Fatalf("exit %d\n%s", code, out)
		}
	})
}
