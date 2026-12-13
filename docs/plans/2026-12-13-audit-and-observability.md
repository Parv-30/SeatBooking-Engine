# Audit Service and Operational Logging Implementation Plan (sub-project 4)

**Goal:** Every business event lands in a tamper-evident, searchable audit trail, and every request can be followed through logs, traces and metrics with one trace id.

**Architecture:** A new Go service `services/audit` consumes all five topics, buffers by chain, appends hash chains per `(producer, aggregateId)` into an insert-only Postgres schema, verifies them against signed checkpoint files kept outside the database, and serves a small admin read API. Observability is an optional Compose profile `obs` (OpenTelemetry Collector, Tempo, Loki, Prometheus, Grafana); services emit traces and metrics, and the core stack behaves as before when `obs` is off.

**Tech Stack:** Go 1.25 module (CI and images on 1.26), pgx 5.9.2, franz-go 1.18.1, `seatflow/libs/events`, `seatflow/libs/platform`, OpenTelemetry Go SDK, `prometheus/client_golang`, Java 21 with Spring Boot 4.1.3, OpenTelemetry Java agent, Micrometer Prometheus registry, Postgres 16, Kafka 3.8, Grafana stack.

**Spec:** `docs/design/2026-12-06-booking-engine-design.md` sections 7 and 8; `docs/rfcs/0002-booking-and-payment-saga.md` section 10 (events, `admin.actions`) and 14.2 (memory, connections). Rules: `docs/project-rules.md` sections 3, 5, 9, 10. Cuts: `docs/deferred-scope.md`.

## Global Constraints

- The event envelope (project-rules.md section 5, `libs/events/schema/envelope.v1.json`) does not change. No new Kafka event type. The only new topic is `audit-service.dlq`.
- Invariant 10: one chain per `(producer, aggregateId)`, appended in `aggregateSeq` order, explicit alerting `GAP` records, `event_hash = SHA-256(previous_hash + canonical_event)`, signed checkpoints outside the database. Arrival order is never business order.
- The `audit_app` role has `SELECT` and `INSERT` only. No task may grant it `UPDATE`, `DELETE` or `TRUNCATE` on any table.
- Invariant 8: the consumer deduplicates on `eventId` through a `processed_event` row written in the same transaction as the audit rows.
- Invariant 11: no card data in logs, traces, metrics or audit rows. Customer identifiers are always masked in API responses; there is no unmask feature.
- Invariant 12: the audit API validates the JWT itself and requires realm role `admin`.
- Every admin search and timeline request is recorded in the hash-chained trail; no data is returned if the record cannot be committed (spec 8.1, fail closed).
- Audit search dimensions are exactly: booking, show, user, correlation id, plus the booking timeline. No search by seat, time range or event type.
- Exactly one Grafana dashboard and exactly three alerts: audit chain broken, double-booking attempt, stuck bookings.
- Tracing and metrics never add a blocking call to the Seat hold path; with `obs` off no exporter runs.
- Images pinned by digest (resolve with `docker buildx imagetools inspect <image:tag>`); new host ports bind 127.0.0.1 only; secrets only from `.env`, never committed, never printed. Never `cat` or grep `deploy/compose/.env`.
- Memory: Docker has about 8 GB. `audit` 128 MB; all `obs` containers together at most 1.2 GB of `mem_limit`. Never run `obs` during a load test.
- Audit Postgres pool: 10 connections (RFC 0002 section 14.2).
- TDD per task: write the tests, see them fail, implement, see them pass, `make lint test`, commit with `git commit <paths>`. No push.
- `docs/project-rules.md` is updated in the task that changes what it describes (ports, commands, profiles).

## What the code does today (read before Task 1)

These are facts found in the repository on 2026-12-13. The design below depends on them.

| Topic | Finding |
|---|---|
| Sequence allocation | Go Seat (`services/seat/internal/outbox/outbox.go`) and Java (`libs/platform/java/.../outbox/OutboxWriter.java`) both upsert `aggregate_seq (producer, aggregate_id)` inside the business transaction and hold the row lock to commit. So `aggregateSeq` starts at 1 and is gapless and commit-ordered for committed events. Neither relay deletes outbox rows. |
| Publish order | Not guaranteed. Both relays retry failed rows after later ones, the Java relay parks a failing topic for up to 30 s, and several replicas interleave. The audit must buffer. |
| Producer names | The real values are `seat` (Seat), `booking` (Booking, falls back to `spring.application.name`), `payment-service` (Payment). The spec and RFC examples say `seat-service` and `booking-service`. Audit must not hard-code producer names except where this plan does. |
| One chain, two topics | `admin.actions` uses `producer=payment-service` and `aggregateId=targetId`. For `RetryVoid` the target is a payment id, so that chain spans `payment.events` and `admin.actions`. Ordering is by `aggregateSeq` across both topics, so the chain key must not contain the topic. The literals `invalid-id` and `refund-policies` are also targets. |
| Lost hold events | `SeatHeld` and `SeatHoldReleased` are written by `hold.AsyncEvents` and are dropped on a full queue, a failed batch or a crash. The drop happens before a sequence is allocated, so it leaves no gap. The audit trail of holds is best effort. A hold that expires by Redis TTL emits nothing. |
| Sequence resets | Seat's Go integration tests (`dbtest.Pool`) truncate `aggregate_seq` in the shared dev database. A repeated sequence with a new `eventId` is then possible and is recorded as `CONFLICT`. Run `make reset` before an audit demo if integration tests ran. |
| Silent services | Notification writes no events, Waiting Room has none. The booking timeline has no "mail sent" entry. |
| Admin denials | Only Payment writes `AdminActionDenied` and `AdminActionFailed`. |
| Trace ids | `httpx.Middleware` and `CorrelationFilter` read `traceparent` or invent a trace id; it goes into the envelope. There are no spans, no exporter and no Kafka trace headers. Booking sweeps restore the booking's stored ids through `saga/Correlation.java`. |
| Metrics | Java services count with Micrometer (`booking_alerts_total`, `saga_stuck_current{step}`, ...) but expose only `health`. Seat has `expvar` values that are not mounted. |
| Database | Schema `audit` with `audit_owner` and `audit_app` (default privileges `SELECT, INSERT`) already exists in `deploy/compose/postgres/init/01-roles-and-schemas.sh`; passwords are in `.env.example`. |

## File structure

```
services/audit/
  go.mod, Dockerfile
  cmd/audit/main.go              wiring, flags -healthcheck, -verify, -checkpoint
  migrations/{embed.go,0001_init.sql}
  internal/config/config.go
  internal/db/{db.go,migrate.go} pool and forward-only migrator
  internal/db/dbtest/dbtest.go   scratch schema for integration tests
  internal/chain/                pure: canonical form, hash, scrub, column extraction
  internal/store/                receive, append, drain, gap sweep, reads
  internal/consume/              Kafka loop and DLQ
  internal/verify/               chain verifier and signed checkpoints
  internal/api/                  admin query API and masking
libs/platform/tracing/           Go OpenTelemetry setup and propagation
deploy/compose/obs/              collector, tempo, prometheus, alert rules, grafana provisioning
tools/demo/audit-tamper.sh
tools/checks/{audit.sh,obs.sh}
```

---

### Task 1: Audit schema and hash-chain core

**Files:**
- Create: `services/audit/go.mod`
- Create: `services/audit/migrations/0001_init.sql`, `services/audit/migrations/embed.go`
- Create: `services/audit/internal/db/db.go`, `services/audit/internal/db/migrate.go`, `services/audit/internal/db/dbtest/dbtest.go`
- Create: `services/audit/internal/chain/chain.go`, `services/audit/internal/chain/fields.go`
- Create: `services/audit/internal/store/store.go`
- Test: `services/audit/internal/chain/chain_test.go`, `services/audit/internal/chain/fields_test.go`, `services/audit/internal/store/store_integration_test.go`
- Modify: `Makefile` (`GO_MODULES`), `.github/workflows/ci.yml` (`go` job matrix)

**Interfaces:**
- Consumes: `events.Parse(raw []byte) (events.Envelope, error)`.
- Produces:
  - `chain.Genesis` (64 zeros), `chain.Canonical(raw []byte) ([]byte, error)`, `chain.Hash(prev string, canonical []byte) string`, `chain.Gap(producer, aggregateID string, from, to int64) []byte`
  - `chain.Fields{ActorRole, CorrelationID, TraceID, BookingID, ShowID, UserID, PaymentID, RefundID, HoldID string}`, `chain.Extract(env events.Envelope) Fields`
  - `chain.Kind` constants `EVENT`, `GAP`, `LATE`, `CONFLICT`
  - `store.New(pool *pgxpool.Pool) *Store`
  - `(*Store).Receive(ctx, consumer, topic string, raw []byte) (Result, error)` with `Result{Duplicate bool; Appended []Appended}` and `Appended{Kind chain.Kind; Type string}`; returns `store.ErrInvalid` (wrapped) for an unusable message
  - `(*Store).SweepGaps(ctx, olderThan time.Duration) (gaps int, appended []Appended, err error)`
  - `(*Store).Pending(ctx) (int64, error)`

- [ ] **Step 1: Module file**

`services/audit/go.mod`:

```
module seatflow/services/audit

go 1.25.0

require (
	github.com/google/uuid v1.6.0
	github.com/jackc/pgx/v5 v5.9.2
	seatflow/libs/events v0.0.0
	seatflow/libs/platform v0.0.0
)

replace seatflow/libs/platform => ../../libs/platform

replace seatflow/libs/events => ../../libs/events
```

Add `services/audit` to `GO_MODULES` in `Makefile` and to the `go` matrix in `.github/workflows/ci.yml`.

- [ ] **Step 2: Migration**

`services/audit/migrations/0001_init.sql`:

```sql
-- Every table is insert-only for audit_app (default privileges SELECT, INSERT).
CREATE TABLE processed_event (
  consumer text NOT NULL,
  event_id uuid NOT NULL,
  at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, event_id)
);

-- What arrived, in canonical form. A row with no audit_event row of the same event_id is still buffered.
CREATE TABLE audit_received (
  event_id      uuid PRIMARY KEY,
  producer      text   NOT NULL,
  aggregate_id  text   NOT NULL,
  aggregate_seq bigint NOT NULL,
  topic         text   NOT NULL,
  canonical     text   NOT NULL,
  received_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX audit_received_chain_idx ON audit_received (producer, aggregate_id, aggregate_seq);

CREATE TABLE audit_event (
  id                bigserial PRIMARY KEY,
  producer          text   NOT NULL,
  aggregate_id      text   NOT NULL,
  chain_index       bigint NOT NULL,          -- position in the chain, 1..n; what the hashes link
  kind              text   NOT NULL CHECK (kind IN ('EVENT','GAP','LATE','CONFLICT')),
  sequence_number   bigint NOT NULL,          -- aggregateSeq; first missing one for a GAP
  sequence_to       bigint NOT NULL,          -- same as sequence_number except for a GAP
  event_id          uuid,
  event_type        text   NOT NULL,
  previous_hash     text   NOT NULL,
  event_hash        text   NOT NULL,
  canonical_payload text   NOT NULL,          -- text, never jsonb: the hashed bytes must not be rewritten
  occurred_at       timestamptz NOT NULL,
  recorded_at       timestamptz NOT NULL DEFAULT now(),  -- not hashed
  actor_role     text, correlation_id text, trace_id   text,
  booking_id     text, show_id        text, user_id    text,
  payment_id     text, refund_id      text, hold_id    text,
  UNIQUE (producer, aggregate_id, chain_index)
);
CREATE UNIQUE INDEX audit_event_seq_idx ON audit_event (producer, aggregate_id, sequence_number) WHERE kind = 'EVENT';
CREATE UNIQUE INDEX audit_event_id_idx ON audit_event (event_id) WHERE event_id IS NOT NULL;
CREATE INDEX audit_event_booking_idx ON audit_event (booking_id) WHERE booking_id IS NOT NULL;
CREATE INDEX audit_event_show_idx ON audit_event (show_id, id) WHERE show_id IS NOT NULL;
CREATE INDEX audit_event_user_idx ON audit_event (user_id, id) WHERE user_id IS NOT NULL;
CREATE INDEX audit_event_corr_idx ON audit_event (correlation_id, id);
CREATE INDEX audit_event_payment_idx ON audit_event (payment_id) WHERE payment_id IS NOT NULL;
CREATE INDEX audit_event_refund_idx ON audit_event (refund_id) WHERE refund_id IS NOT NULL;
CREATE INDEX audit_event_hold_idx ON audit_event (hold_id) WHERE hold_id IS NOT NULL;
CREATE INDEX audit_event_aggregate_idx ON audit_event (aggregate_id);
```

- [ ] **Step 3: Pool, migrator, test harness**

`internal/db/db.go`: `Open(ctx, url string, maxConns int32) (*pgxpool.Pool, error)`, the body of `OpenSized` in `services/seat/internal/db/db.go`.

`internal/db/migrate.go`: copy `services/seat/internal/db/migrate.go` (it is `internal` to Seat, so it cannot be imported; moving it to `libs/platform` would mix a Seat refactor into this task). Change the lock key to `0x5EA7F100002` and, after the migrations loop, run as the owner:

```go
// The migration history is not audit data, but the app role must not be able to fake it.
if _, err := conn.Exec(ctx, `DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'audit_app') THEN
    REVOKE INSERT ON schema_migrations FROM audit_app;
  END IF; END $$`); err != nil {
	return fmt.Errorf("migrate grants: %w", err)
}
```

`internal/db/dbtest/dbtest.go` (`//go:build integration`): `Pool(t) *pgxpool.Pool` follows `scratch` in `tools/reconcile/integration_test.go`: connect with the Compose admin role (env or `deploy/compose/.env`), `CREATE SCHEMA audit_t_<random>`, run `db.MigrateFS` with `search_path` set to it, drop the schema in `t.Cleanup`. The running stack must be up; the live `audit` schema is never touched.

- [ ] **Step 4: Failing unit tests for the pure chain**

`internal/chain/chain_test.go`:

```go
func TestCanonicalIgnoresKeyOrderAndSpacing(t *testing.T) {
	a, _ := chain.Canonical([]byte(`{"b":2, "a":{"y":1,"x":"<&>"}}`))
	b, _ := chain.Canonical([]byte(`{"a":{"x":"<&>","y":1},"b":2}`))
	if string(a) != string(b) || string(a) != `{"a":{"x":"<&>","y":1},"b":2}` {
		t.Fatalf("got %s / %s", a, b)
	}
}

func TestCanonicalKeepsLargeIntegers(t *testing.T) {
	got, _ := chain.Canonical([]byte(`{"n":9007199254740993}`))
	if string(got) != `{"n":9007199254740993}` {
		t.Fatalf("got %s", got)
	}
}

func TestCanonicalScrubsForbiddenKeys(t *testing.T) {
	got, _ := chain.Canonical([]byte(`{"payload":{"cardToken":"tok_1","nested":[{"email":"a@b.c"}]}}`))
	if strings.Contains(string(got), "tok_1") || strings.Contains(string(got), "a@b.c") {
		t.Fatalf("sensitive value kept: %s", got)
	}
}

func TestHashChangesWithPreviousHashAndContent(t *testing.T) {
	h1 := chain.Hash(chain.Genesis, []byte(`{"a":1}`))
	if len(h1) != 64 || h1 == chain.Hash(h1, []byte(`{"a":1}`)) || h1 == chain.Hash(chain.Genesis, []byte(`{"a":2}`)) {
		t.Fatal("hash does not depend on both inputs")
	}
}
```

`internal/chain/fields_test.go`: a table test with these cases (build each envelope with `events.Envelope{...}` and a JSON payload).

| Case | Envelope | Expected |
|---|---|---|
| customer booking event | producer `booking`, actor `u1/customer`, payload `{"bookingId":"b1","showId":"s1"}` | BookingID `b1`, ShowID `s1`, UserID `u1` |
| seat hold | producer `seat`, aggregateId `s1`, actor `u1/customer`, payload `{"showId":"s1","holdId":"h1"}` | ShowID `s1`, HoldID `h1`, UserID `u1` |
| system reservation expiry | producer `seat`, actor `seat-service/system`, payload `{"bookingId":"b1"}` | UserID empty |
| reserve payload user | actor `seat-service/system`, payload `{"userId":"u2"}` | UserID `u2` |
| seat event without showId | producer `seat`, aggregateId `s9` | ShowID `s9` |
| payment event | producer `payment-service`, payload `{"paymentId":"p1","bookingId":"b1","refundId":"r1"}` | PaymentID, BookingID, RefundID set, UserID empty |

Run: `cd services/audit && go test ./internal/chain/`. Expected: FAIL, undefined functions.

- [ ] **Step 5: Implement the chain package**

```go
// Genesis is previous_hash of the first row of a chain.
var Genesis = strings.Repeat("0", 64)

var forbidden = map[string]bool{"cardNumber": true, "pan": true, "cvv": true, "cvc": true, "cardToken": true,
	"email": true, "name": true, "contactEmail": true, "contactName": true, "token": true}

// Canonical re-encodes raw with sorted keys, no HTML escaping and numbers kept as written; values of
// forbidden keys are replaced, so card data and contact data never reach a row.
func Canonical(raw []byte) ([]byte, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var doc any
	if err := dec.Decode(&doc); err != nil {
		return nil, fmt.Errorf("canonical: %w", err)
	}
	scrub(doc)
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(doc); err != nil {
		return nil, fmt.Errorf("canonical: %w", err)
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n")), nil
}

func scrub(v any) {
	switch t := v.(type) {
	case map[string]any:
		for k, c := range t {
			if forbidden[k] {
				t[k] = "***"
				continue
			}
			scrub(c)
		}
	case []any:
		for _, c := range t {
			scrub(c)
		}
	}
}

// Hash is SHA-256(previous_hash + canonical_event), hex.
func Hash(prev string, canonical []byte) string {
	h := sha256.New()
	h.Write([]byte(prev))
	h.Write(canonical)
	return hex.EncodeToString(h.Sum(nil))
}

// Gap is the canonical content of a GAP row.
func Gap(producer, aggregateID string, from, to int64) []byte {
	raw, _ := json.Marshal(map[string]any{"type": "GAP", "producer": producer, "aggregateId": aggregateID,
		"fromSeq": from, "toSeq": to}) // strings and integers only: cannot fail
	b, _ := Canonical(raw)
	return b
}
```

`Extract`: unmarshal the payload into `map[string]any`, take string values by exact key; `UserID` is `env.Actor.ID` when `env.Actor.Role == "customer"`, else payload `userId`; `ShowID` falls back to `AggregateID` when `Producer == "seat"`; `BookingID` falls back to `AggregateID` when `Producer == "booking"`; `ActorRole`, `CorrelationID`, `TraceID` from the envelope.

Run the tests again. Expected: PASS.

- [ ] **Step 6: Failing store integration tests**

`internal/store/store_integration_test.go` (`//go:build integration`). Helper `ev(producer, agg string, seq int64) []byte` builds a valid envelope with a fresh `eventId` and payload `{"bookingId":"<agg>"}`; `rows(t, pool, producer, agg)` returns `(chain_index, kind, sequence_number, sequence_to)` ordered by `chain_index`. Cases, each a test function:

| Test | Input | Expected rows |
|---|---|---|
| `TestInOrder` | seq 1, 2, 3 | EVENT 1, 2, 3; hashes link from `chain.Genesis` |
| `TestOutOfOrderIsBuffered` | seq 2 (no rows yet, `Pending`=1), then 1 | EVENT 1, 2; `Pending`=0 |
| `TestDuplicateEventID` | same bytes twice | second returns `Duplicate`, one row |
| `TestGapAfterTimeout` | seq 1, 4; `SweepGaps(ctx, time.Hour)` appends nothing; `SweepGaps(ctx, 0)` | EVENT 1, GAP 2..3, EVENT 4 |
| `TestLateAfterGap` | then seq 2 | LATE with sequence 2 appended at the head |
| `TestConflictSameSeq` | seq 1, then another event with seq 1 | EVENT 1, CONFLICT 1 |
| `TestTwoBufferedSameSeq` | two events with seq 2, then seq 1 | EVENT 1, EVENT 2, CONFLICT 2 |
| `TestSameAggregateTwoProducers` | `seat/x` seq 1 and `catalog/x` seq 1 | two chains, one EVENT each |
| `TestTwoTopicsOneChain` | `payment-service/p1` seq 2 on `admin.actions`, seq 1 on `payment.events` | EVENT 1, 2 |
| `TestConcurrentReceive` | 50 events of one chain from 8 goroutines | 50 EVENT rows, sequence equals chain_index |
| `TestInvalid` | `not json`; a valid envelope with `aggregateSeq` 0 | `errors.Is(err, store.ErrInvalid)`, nothing written |

Run: `go test -tags integration -p 1 ./internal/store/`. Expected: FAIL.

- [ ] **Step 7: Implement the store**

```go
var ErrInvalid = errors.New("audit: invalid message")

// Receive records one message: inbox row, buffered copy and every row it unblocks, in one transaction.
func (s *Store) Receive(ctx context.Context, consumer, topic string, raw []byte) (Result, error) {
	env, err := events.Parse(raw)
	if err != nil {
		return Result{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	if env.AggregateSeq < 1 {
		return Result{}, fmt.Errorf("%w: aggregateSeq %d", ErrInvalid, env.AggregateSeq)
	}
	id, err := uuid.Parse(env.EventID)
	if err != nil {
		return Result{}, fmt.Errorf("%w: eventId", ErrInvalid)
	}
	canon, err := chain.Canonical(raw)
	if err != nil {
		return Result{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	var res Result
	err = s.inChain(ctx, env.Producer, env.AggregateID, func(tx pgx.Tx) error {
		tag, err := tx.Exec(ctx, `INSERT INTO processed_event (consumer, event_id) VALUES ($1,$2)
			ON CONFLICT (consumer, event_id) DO NOTHING`, consumer, id)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			res.Duplicate = true
			return nil
		}
		if _, err := tx.Exec(ctx, `INSERT INTO audit_received
			(event_id, producer, aggregate_id, aggregate_seq, topic, canonical) VALUES ($1,$2,$3,$4,$5,$6)`,
			id, env.Producer, env.AggregateID, env.AggregateSeq, topic, string(canon)); err != nil {
			return err
		}
		head, err := readHead(ctx, tx, env.Producer, env.AggregateID)
		if err != nil {
			return err
		}
		if env.AggregateSeq < head.next { // late or conflicting: append now
			return s.appendEvent(ctx, tx, &head, id, canon, &res)
		}
		return s.drain(ctx, tx, &head, &res)
	})
	return res, err
}
```

- `inChain` begins a transaction, takes `SELECT pg_advisory_xact_lock(hashtextextended($1 || chr(31) || $2, 0))`, runs `fn`, commits. The app role has no `UPDATE`, so `SELECT ... FOR UPDATE` is not available; the advisory lock is the per-chain serialisation.
- `head{producer, aggregateID, hash string; index, next int64}`; `readHead` takes `(chain_index, event_hash)` of the highest `chain_index` (default `0, chain.Genesis`) and `next = coalesce(max(sequence_to),0)+1`.
- `appendEvent` parses `canon` with `events.Parse`, classifies: `seq == head.next` is `EVENT`; `seq < head.next` with an `EVENT` row of that sequence is `CONFLICT`, without one is `LATE`. It inserts the row with `chain_index = head.index+1`, `previous_hash = head.hash`, `event_hash = chain.Hash(head.hash, canon)`, columns from `chain.Extract`, `occurred_at = env.OccurredAt`; updates `head` in memory (and `head.next` only for `EVENT`); appends `{kind, type}` to `res.Appended`.
- `drain` loops: `SELECT event_id, canonical FROM audit_received r WHERE producer=$1 AND aggregate_id=$2 AND aggregate_seq=$3 AND NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id=r.event_id) ORDER BY received_at, event_id` with `$3 = head.next`; stops when no row, else reads all matching rows and appends each (the first is `EVENT`, the rest `CONFLICT`).
- `SweepGaps` lists chains with `SELECT producer, aggregate_id FROM audit_received r WHERE received_at <= now() - $1::interval AND NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id = r.event_id) GROUP BY 1,2`, then per chain inside `inChain`: re-read the head, find `min(aggregate_seq)` among buffered rows; if it exceeds `head.next`, append a `GAP` row (`sequence_number = head.next`, `sequence_to = min-1`, `event_type 'GAP'`, `event_id NULL`, canonical `chain.Gap(...)`, `occurred_at = now()`), then `drain`.
- `Pending` counts buffered rows.

Run: `go test -tags integration -p 1 -race ./...`. Expected: PASS.

- [ ] **Step 8: Commit** `feat(audit): insert-only schema and per-aggregate hash chains with gap records`

---

### Task 2: Audit service runtime and Compose

**Files:**
- Create: `services/audit/internal/config/config.go`, `services/audit/internal/consume/consume.go`, `services/audit/cmd/audit/main.go`, `services/audit/Dockerfile`, `tools/checks/audit.sh`
- Modify: `deploy/compose/docker-compose.yml`, `deploy/compose/kafka/create-topics.sh`, `deploy/compose/.env.example`, `Makefile` (`APP_SERVICES`, `smoke`), `tools/lib.sh` (`AUDIT_URL`), `.github/workflows/ci.yml` (`scan-images` matrix), `docs/project-rules.md`
- Test: `services/audit/internal/consume/consume_integration_test.go`, `services/audit/internal/config/config_test.go`

**Interfaces:**
- Consumes: `store.Store` from Task 1.
- Produces:
  - `consume.Run(ctx, consume.Config{Brokers []string; Group string; Topics []string; Receive func(ctx, topic string, raw []byte, headers []kgo.RecordHeader) (store.Result, error); Log *slog.Logger}) error`
  - Metrics on `/metrics`: `audit_events_appended_total{kind}`, `audit_pending_events`, `audit_consumer_dlq_total`
  - HTTP: `/healthz`, `/readyz` (Postgres), `/metrics`; host port `AUDIT_HOST_PORT` 8096
  - `config.Config` fields: `ListenAddr, DBURL, MigrateDBURL string; RunMigrations bool; KafkaBrokers []string; GapTimeout (AUDIT_GAP_TIMEOUT, 60s), SweepInterval (AUDIT_GAP_SWEEP_INTERVAL, 10s), VerifyInterval (AUDIT_VERIFY_INTERVAL, 60s), CheckpointInterval (AUDIT_CHECKPOINT_INTERVAL, 5m); CheckpointFile (AUDIT_CHECKPOINT_FILE, /var/lib/audit/checkpoints.jsonl); CheckpointKeyB64, KeycloakIssuer, KeycloakJWKSURL, KeycloakAudience (seatflow-api)`

The gap timeout of 60 s is above the Java relay's 30 s topic cooldown, so a slow topic does not create a false gap.

- [ ] **Step 1: Failing consumer test** (running stack, unique topic and group names created with `kadm`, deleted after):

```go
func TestPoisonGoesToDLQAndTransientErrorsDoNot(t *testing.T) {
	topic, group := newTopic(t), "audit-test-"+uuid.NewString()[:8]
	createTopic(t, group+".dlq")
	var calls atomic.Int32
	seen := make(chan string, 8)
	receive := func(_ context.Context, _ string, raw []byte, _ []kgo.RecordHeader) (store.Result, error) {
		switch string(raw) {
		case "poison":
			return store.Result{}, fmt.Errorf("%w: bad", store.ErrInvalid)
		case "flaky":
			if calls.Add(1) < 6 {
				return store.Result{}, errors.New("database down")
			}
		}
		seen <- string(raw)
		return store.Result{}, nil
	}
	start(t, consume.Config{Brokers: brokers, Group: group, Topics: []string{topic}, Receive: receive})
	produce(t, topic, "poison", "flaky", "after")
	expect(t, seen, "flaky", "after")           // the flaky record was retried 6 times, never dead-lettered
	expectRecords(t, group+".dlq", "poison")    // only the invalid one
}
```

`config_test.go`: missing `AUDIT_DB_URL` is an error; defaults are as listed above.

Run: `go test -tags integration ./internal/consume/`. Expected: FAIL.

- [ ] **Step 2: Implement the consumer**

Model it on `services/seat/internal/inbox/kafka.go` (manual per-record commit, `ConsumeResetOffset(AtStart)`, `DisableAutoCommit`, backoff with jitter) with one difference: only `errors.Is(err, store.ErrInvalid)` goes to `<group>.dlq` (keeping the headers and adding `dlq-error`); every other error is retried until it succeeds or the context ends, capped at 30 s between tries, with an `Error` log every 10th attempt. A dead-lettered event would otherwise surface as a `GAP` for a database blip.

- [ ] **Step 3: Main**

`main.go` mirrors `services/seat/cmd/seat/main.go`: `-healthcheck` via `healthcheck.Requested`, `logx.New("audit")`, migrate when `AUDIT_RUN_MIGRATIONS=1`, pool of 10, `consume.Run` with group `audit-service` and topics `booking.events, seat.events, payment.events, catalog.events, admin.actions`, a ticker calling `SweepGaps(ctx, cfg.GapTimeout)` that logs each gap at `Error` with `alert=audit_gap`, graceful shutdown. Metrics use `github.com/prometheus/client_golang` (new dependency: histograms and label handling are not worth writing by hand); initialise every `kind` label to 0 at start so `increase()` sees the first gap. `Receive` passes group name as the `processed_event` consumer.

- [ ] **Step 4: Dockerfile and Compose**

`services/audit/Dockerfile`: copy `services/seat/Dockerfile`, build `./cmd/audit`, and add a writable data directory:

```dockerfile
# in the build stage
RUN mkdir -p /out/data
# in the run stage
COPY --from=build --chown=65532:65532 /out/data /var/lib/audit
```

Compose service `audit`: profile `core`; `depends_on` postgres, kafka, kafka-init, keycloak; environment `AUDIT_DB_URL=postgres://audit_app:${AUDIT_APP_PASSWORD}@postgres:5432/${POSTGRES_DB}`, `AUDIT_MIGRATE_DB_URL` with `audit_owner`, `AUDIT_RUN_MIGRATIONS: "1"`, `KAFKA_BROKERS`, `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL` (as Seat); port `127.0.0.1:${AUDIT_HOST_PORT:-8096}:8080`; `mem_limit: 128m`; volume `auditdata:/var/lib/audit`; healthcheck `["CMD","/audit","-healthcheck"]`. Add volume `auditdata`. Add `create audit-service.dlq 1` to `create-topics.sh`, `# AUDIT_HOST_PORT=8096` to `.env.example`, `AUDIT_HOST_PORT=18096` to the `e2e-env` loop and `AUDIT_HOST_PORT` to `E2E_CLEAR`, and `image: sf-e2e/audit:e2e` to `docker-compose.e2e.yml`.

- [ ] **Step 5: Smoke check** `tools/checks/audit.sh`, added to `make smoke`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "audit:"
http GET "$AUDIT_URL/readyz"; assert_eq "/readyz is 200" "200" "$HTTP_CODE"
app() { sql_as audit_app "$(pw audit APP)" "$1"; }
assert_succeeds "audit_app reads audit_event" app "SELECT count(*) FROM audit_event"
assert_fails_with "audit_app cannot UPDATE audit_event" "permission denied" app "UPDATE audit_event SET kind = 'EVENT' WHERE false"
assert_fails_with "audit_app cannot DELETE audit_event" "permission denied" app "DELETE FROM audit_event WHERE false"
assert_fails_with "audit_app cannot UPDATE processed_event" "permission denied" app "UPDATE processed_event SET at = now() WHERE false"
assert_fails_with "audit_app cannot write migrations" "permission denied" app "INSERT INTO schema_migrations (version, checksum) VALUES ('x','x')"
SHOW="$(uuid)"
compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 4 >/dev/null 2>&1
http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$(kc_user_token customer1)" '{"seatIds":["A1"],"showVersion":1}' -H "Idempotency-Key: $(uuid)"
assert_eq "hold is created" "201" "$HTTP_CODE"
held() { [ "$(app "SELECT count(*) FROM audit_event WHERE show_id = '$SHOW' AND event_type = 'SeatHeld'")" = "1" ]; }
assert_succeeds "the hold reaches the audit trail within 30 s" wait_for 30 held
finish
```

- [ ] **Step 6: Verify** `make up && make smoke`. Expected: all checks pass including `audit:`. `make test-int` passes (audit is now in `APP_SERVICES`).

- [ ] **Step 7: Commit** `feat(audit): consumer, gap sweeper and Compose service` (update `docs/project-rules.md` sections 2, 6, 7: audit built, port, `audit-service.dlq`, pool).

---

### Task 3: Verifier, signed checkpoints and tamper demo

**Files:**
- Create: `services/audit/internal/verify/verify.go`, `services/audit/internal/verify/checkpoint.go`, `tools/demo/audit-tamper.sh`
- Modify: `services/audit/cmd/audit/main.go`, `tools/devkeys/main.go`, `tools/devkeys/main_test.go`, `Makefile` (`env`, `audit-demo`), `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example` (comment), `docs/project-rules.md`
- Test: `services/audit/internal/verify/verify_integration_test.go`, `services/audit/internal/verify/checkpoint_test.go`

**Interfaces:**
- Consumes: `chain.Hash`, `chain.Extract`, `chain.Gap`, the Task 1 schema.
- Produces:
  - `verify.Break{Producer, AggregateID string; ChainIndex int64; Reason string}`
  - `verify.Chains(ctx, pool) ([]Break, error)`
  - `verify.LoadCheckpoints(path string, pub ed25519.PublicKey) ([]Checkpoint, []Break, error)`
  - `verify.WriteCheckpoint(ctx, pool, path string, priv ed25519.PrivateKey) (heads int, err error)`
  - `verify.All(ctx, pool, path string, pub ed25519.PublicKey) ([]Break, error)`
  - CLI: `/audit -verify` (exit 0 clean, 1 breaks, 2 could not run; one JSON line per break), `/audit -checkpoint`
  - Metrics: `audit_chain_breaks` (gauge), `audit_last_verify_success_timestamp_seconds`
  - Env: `AUDIT_CHECKPOINT_KEY_B64` (Ed25519 private key, `tools/devkeys -audit`)

Checkpoint file: one JSON object per line.

```go
type Head struct {
	Producer    string `json:"producer"`
	AggregateID string `json:"aggregateId"`
	ChainIndex  int64  `json:"chainIndex"`
	Hash        string `json:"hash"`
}
type Checkpoint struct {
	N         int64     `json:"n"`         // 1, 2, 3, ...
	At        time.Time `json:"at"`
	Prev      string    `json:"prev"`      // signature of the previous line, "" for the first
	Heads     []Head    `json:"heads"`     // only chains that moved since the previous checkpoint
	Signature string    `json:"signature"` // base64 Ed25519 over chain.Canonical of the object without signature
}
```

- [ ] **Step 1: Failing tests.** Build chains with `store.Receive` in a scratch schema, then tamper with the admin role (the pool from `dbtest` is the admin). Each case asserts exactly which `Break` comes back:

| Test | Tampering | Expected |
|---|---|---|
| `TestClean` | none | no breaks |
| `TestEditedPayload` | `UPDATE audit_event SET canonical_payload = replace(canonical_payload,'b1','b2') WHERE chain_index=2` | break at index 2, reason `HASH` |
| `TestEditedColumn` | `UPDATE audit_event SET booking_id='other' WHERE chain_index=2` | index 2, `COLUMN` |
| `TestDeletedMiddleRow` | delete index 2 | index 3, `INDEX` |
| `TestRewrittenChain` | change row 2 and recompute all later hashes | `Chains` clean, `All` (with an earlier checkpoint) reports `CHECKPOINT` |
| `TestTruncatedTail` | delete the last row after a checkpoint | `CHECKPOINT` |
| `TestDroppedChain` | delete a whole chain after a checkpoint | `CHECKPOINT` |
| `TestEditedCheckpointFile` | change a hash in the file | `SIGNATURE` |
| `TestRemovedCheckpointLine` | remove line 2 of 3 | `SEQUENCE` |
| `TestGapAndLateRowsVerify` | chains containing GAP, LATE, CONFLICT | no breaks |

`checkpoint_test.go` covers sign, load and the second checkpoint listing only moved chains.

- [ ] **Step 2: Implement `Chains`.** Stream `SELECT ... FROM audit_event ORDER BY producer, aggregate_id, chain_index` and, per chain, check in this order, reporting the first failure of a chain only:
  - `INDEX`: `chain_index` is 1, 2, 3, ...
  - `LINK`: `previous_hash` equals the prior `event_hash` (`chain.Genesis` first)
  - `HASH`: `event_hash == chain.Hash(previous_hash, canonical_payload)`
  - `COLUMN`: for event rows, `events.Parse(canonical_payload)` and `chain.Extract` must equal `producer, aggregate_id, event_id, event_type, sequence_number, actor_role, correlation_id, trace_id, booking_id, show_id, user_id, payment_id, refund_id, hold_id, occurred_at` (to the microsecond); for `GAP` rows `canonical_payload` equals `chain.Gap(producer, aggregate_id, sequence_number, sequence_to)`
  - `SEQUENCE`: `EVENT` has `sequence_number == next`; `GAP` starts at `next`; `LATE` and `CONFLICT` have `sequence_number < next`; `EVENT` and `GAP` advance `next` to `sequence_to+1`

`All` adds `LoadCheckpoints` (signature, `n` contiguous, `prev` link) and checks every listed head exists with that hash (`SELECT event_hash ... WHERE producer=$1 AND aggregate_id=$2 AND chain_index=$3`).

`WriteCheckpoint` reads the current heads (`SELECT DISTINCT ON (producer, aggregate_id) ... ORDER BY producer, aggregate_id, chain_index DESC`), drops those unchanged against the file, and appends one line with `O_APPEND` and `fsync`; it writes nothing when no chain moved. The service and `/audit -checkpoint` can run at once, so it holds `path + ".lock"` (created with `O_EXCL`, removed afterwards, ignored when older than a minute) while reading and appending.

- [ ] **Step 3: Wire it.** `devkeys -audit` prints `AUDIT_CHECKPOINT_KEY_B64=<base64 private key>` (test: the value decodes to 64 bytes). `make env` adds it when absent (`grep -q '^AUDIT_CHECKPOINT_KEY_B64=' "$$f" || go run tools/devkeys/main.go -audit >> "$$f"`). Compose passes it to `audit`. In the service, two tickers: `All` every `VerifyInterval` (set the gauge; log each break at `Error` with `alert=audit_chain_broken`) and `WriteCheckpoint` every `CheckpointInterval` and once at shutdown.

- [ ] **Step 4: Demo script** `tools/demo/audit-tamper.sh`, run by `make audit-demo` (needs the stack and at least one audit row; `make smoke` provides them):

```bash
#!/usr/bin/env bash
# Shows that a hand-edited audit row is caught. Edits one row and puts it back.
. "$(dirname "$0")/../lib.sh"
owner() { sql_as audit_owner "$(pw audit OWNER)" "$1"; }
verify() { compose exec -T audit /audit -verify; }
id="$(owner "SELECT id FROM audit_event WHERE kind = 'EVENT' ORDER BY id DESC LIMIT 1")"
[ -n "$id" ] || { echo "no audit rows yet: run make smoke first"; exit 2; }
compose exec -T audit /audit -checkpoint
echo "1. verify before:"; verify
echo "2. the application role cannot edit:"
sql_as audit_app "$(pw audit APP)" "UPDATE audit_event SET event_type = 'X' WHERE id = $id" || true
echo "3. the schema owner edits row $id by hand"
owner "UPDATE audit_event SET canonical_payload = replace(canonical_payload, '\"version\":1', '\"version\":2') WHERE id = $id" >/dev/null
restore() { owner "UPDATE audit_event SET canonical_payload = replace(canonical_payload, '\"version\":2', '\"version\":1') WHERE id = $id" >/dev/null; }
trap restore EXIT
echo "4. verify after (expected to fail):"
if verify; then echo "FAIL: the edit was not detected"; exit 1; else echo "detected"; fi
[ -z "${HOLD:-}" ] || { echo "keeping the edit for ${HOLD}s so the running service raises the alert"; sleep "$HOLD"; }
echo "5. restoring"; restore; trap - EXIT; verify
```

- [ ] **Step 5: Verify** `cd services/audit && go test -tags integration -p 1 -race ./...` passes; `make audit-demo` prints one break with reason `HASH` at step 4 and a clean result at step 5.

- [ ] **Step 6: Commit** `feat(audit): chain verifier, signed checkpoints and tamper demo` (`docs/project-rules.md`: `make audit-demo`, `AUDIT_CHECKPOINT_KEY_B64`).

---

### Task 4: Admin query API and booking timeline

**Files:**
- Create: `services/audit/internal/store/read.go`, `services/audit/internal/store/record.go`, `services/audit/internal/api/router.go`, `services/audit/internal/api/mask.go`
- Modify: `services/audit/cmd/audit/main.go`, `tools/checks/audit.sh`, `docs/project-rules.md`
- Test: `services/audit/internal/api/router_test.go`, `services/audit/internal/api/mask_test.go`, `services/audit/internal/store/read_integration_test.go`, `services/audit/internal/store/record_integration_test.go`

**Interfaces:**
- Consumes: the schema; Task 1's `inChain`, `readHead`, `appendEvent`; `envx.New`; `authn.Verifier.Middleware()` with no role (the router checks `admin` itself, so a refusal can be recorded); `httpx.Middleware`, `httpx.WriteError`.
- Produces:
  - `store.Row` (all `audit_event` columns), `store.Filter{BookingID, ShowID, UserID, CorrelationID string; AfterID int64; Limit int}`
  - `(*Store).Search(ctx, f Filter) ([]Row, error)` ordered by `id`
  - `(*Store).Timeline(ctx, bookingID string) ([]Row, error)` ordered by `occurred_at, producer, aggregate_id, chain_index`
  - `store.Access{Action, Filter, Value string; Limit int; AfterID int64; Result string; Rows int}` with `Action` `SEARCH|TIMELINE` and `Result` `OK|BAD_REQUEST|FORBIDDEN|ERROR`
  - `(*Store).Record(ctx context.Context, actor events.Actor, a Access) error`: appends one `AuditSearched` row to the chain (`audit-service`, `admin-api`)
  - `GET /admin/v1/audit/events?bookingId=|showId=|userId=|correlationId=&limit=&afterId=` answers `{"items":[Item],"nextAfterId":123}`
  - `GET /admin/v1/audit/bookings/{bookingId}/timeline` answers `{"bookingId":"...","items":[Item]}`

`Item` JSON: `id, producer, aggregateId, chainIndex, kind, aggregateSeq, aggregateSeqTo, eventId, type, occurredAt, recordedAt, actor{id,role}, correlationId, causationId, traceId, payload`.

- [ ] **Step 1: Failing tests**

Timeline, against a scratch schema: receive these eight events (rows 1 and 3 have actor `u1/customer`, row 8 has `u2/customer`, rows 4 to 7 are `system` except row 6, `admin`), then `Timeline("b1")` must return the first seven in time order and not the eighth.

| # | producer / aggregate / seq | type and payload keys |
|---|---|---|
| 1 | seat / s1 / 1 | `SeatHeld` holdId h1, showId s1 |
| 2 | booking / b1 / 1 | `BookingCreated` bookingId b1 (actor customer u1) |
| 3 | seat / s1 / 2 | `SeatsReserved` bookingId b1, holdId h1 |
| 4 | payment-service / p1 / 1 | `PaymentInitiated` paymentId p1, bookingId b1 |
| 5 | payment-service / p1 / 2 | `LedgerTransactionPosted` (no bookingId) |
| 6 | payment-service / p1 / 3 | `AdminActionFailed` targetId p1 |
| 7 | booking / b1 / 2 | `BookingConfirmed` bookingId b1 |
| 8 | seat / s1 / 3 | `SeatHeld` holdId h2 |

`Search` cases: `UserID u1` returns rows 1 to 7 (the user's own rows, plus everything of the bookings they appear in); `ShowID s1` returns 1, 3, 8; `CorrelationID` exact match; `Limit` 2 with `AfterID` pages without repeats.

Router tests with a fake store and `authn.WithUser` or `authntest` tokens: no token 401; `customer` 403; `support` 403; `admin` 200; zero or two filters 400 `ONE_FILTER_REQUIRED`; `limit=500` is clamped to 200; `POST` 405.

Mask test:

```go
func TestCustomerIdentifiersAreMasked(t *testing.T) {
	item := api.Mask(row("customer", "3f2a1c9e-1111-2222-3333-444455556666",
		`{"actor":{"id":"3f2a1c9e-1111-2222-3333-444455556666","role":"customer"},"payload":{"userId":"3f2a1c9e-1111-2222-3333-444455556666","note":"3f2a1c9e-1111-2222-3333-444455556666"}}`))
	body, _ := json.Marshal(item)
	if bytes.Contains(body, []byte("444455556666")) || item.Actor.ID != "3f2a1c9e****" {
		t.Fatalf("not masked: %s", body)
	}
}
```

Access records (`record_integration_test.go`, scratch schema):

```go
func TestSearchesFormAVerifiableChainWithoutPersonalData(t *testing.T) {
	pool := dbtest.Pool(t)
	s := store.New(pool)
	admin := events.Actor{ID: "admin-1", Role: "admin"}
	ctx := context.Background()
	for _, a := range []store.Access{
		{Action: "SEARCH", Filter: "userId", Value: "3f2a1c9e-1111-2222-3333-444455556666", Limit: 50, Result: "OK", Rows: 7},
		{Action: "TIMELINE", Filter: "bookingId", Value: "b1", Result: "OK", Rows: 7},
	} {
		if err := s.Record(ctx, admin, a); err != nil {
			t.Fatal(err)
		}
	}
	var n, seq, withBooking int
	var body string
	if err := pool.QueryRow(ctx, `SELECT count(*), max(sequence_number), count(booking_id), string_agg(canonical_payload, '')
		FROM audit_event WHERE producer = 'audit-service' AND aggregate_id = 'admin-api' AND kind = 'EVENT'`).
		Scan(&n, &seq, &withBooking, &body); err != nil {
		t.Fatal(err)
	}
	if n != 2 || seq != 2 || withBooking != 0 || strings.Contains(body, "444455556666") || !strings.Contains(body, `"value":"b1"`) {
		t.Fatalf("n=%d seq=%d withBooking=%d body=%s", n, seq, withBooking, body)
	}
}
```

Router cases with a fake store: a successful search calls `Record` once with `Result: "OK"` and the row count before anything is written to the response; `Record` returning an error gives 503 `AUDIT_UNAVAILABLE` and no items in the body; 400 records `BAD_REQUEST`; a failed query records `ERROR` and answers 500; `customer` and `support` record `FORBIDDEN` and still get 403 when `Record` fails; no token records nothing.

- [ ] **Step 2: Implement**

`record.go`. The row is an ordinary envelope (unchanged format) that is never published to Kafka, so chaining, checkpoints and the verifier apply to it as they are:

```go
func (s *Store) Record(ctx context.Context, actor events.Actor, a Access) error {
	payload := map[string]any{"action": a.Action, "filter": a.Filter, "result": a.Result, "rows": a.Rows,
		"limit": a.Limit, "afterId": a.AfterID}
	if a.Filter != "userId" { // a user id is personal data: only the filter name is kept
		payload["value"] = a.Value
	}
	return s.inChain(ctx, "audit-service", "admin-api", func(tx pgx.Tx) error {
		head, err := readHead(ctx, tx, "audit-service", "admin-api")
		if err != nil {
			return err
		}
		env, err := envx.New("audit-service", "AuditSearched", "admin-api", head.next, actor, ctx, payload)
		if err != nil {
			return err
		}
		raw, err := json.Marshal(env)
		if err != nil {
			return err
		}
		canon, err := chain.Canonical(raw)
		if err != nil {
			return err
		}
		id, err := uuid.Parse(env.EventID)
		if err != nil {
			return err
		}
		var res Result
		return s.appendEvent(ctx, tx, &head, id, canon, &res)
	})
}
```

The payload keys are `filter` and `value`, never `bookingId` or `showId`, so these rows do not appear in booking timelines or show searches. Filter values must match `^[A-Za-z0-9._-]{1,128}$`, else 400 `BAD_FILTER` (recorded with an empty value), so free text such as an e-mail address is never stored. The actor is the token's `sub` with role `admin`, `support`, `customer`, or `system` for any other token. The handler runs the query, calls `Record`, and writes the items only after it returned nil.

Timeline query:

```sql
WITH own AS (SELECT payment_id, refund_id, hold_id FROM audit_event WHERE booking_id = $1),
     pay AS (SELECT DISTINCT payment_id AS id FROM own WHERE payment_id IS NOT NULL),
     ref AS (SELECT DISTINCT refund_id  AS id FROM own WHERE refund_id  IS NOT NULL),
     hld AS (SELECT DISTINCT hold_id    AS id FROM own WHERE hold_id    IS NOT NULL)
SELECT * FROM audit_event e
 WHERE e.booking_id = $1
    OR e.payment_id   IN (SELECT id FROM pay)
    OR e.aggregate_id IN (SELECT id FROM pay UNION SELECT id FROM ref)
    OR e.refund_id    IN (SELECT id FROM ref)
    OR e.hold_id      IN (SELECT id FROM hld)
 ORDER BY e.occurred_at, e.producer, e.aggregate_id, e.chain_index
 LIMIT 500
```

User search: the same query with `bookings AS (SELECT DISTINCT booking_id FROM audit_event WHERE user_id = $1 AND booking_id IS NOT NULL)` in place of the single id (`booking_id IN (SELECT booking_id FROM bookings)` in `own` and in the first condition), plus `OR e.user_id = $1` (holds that never became a booking), then `id > afterId ORDER BY id LIMIT n`. The booking, show and correlation filters are a single equality on their column; the timeline is the expanded view of a booking.

`Mask`: collect the customer identifiers of the row (`user_id` column, `actor.id` when the role is `customer`), then walk the whole decoded envelope and replace every string equal to one of them, and the value of any `userId` key, with the first 8 characters plus `****`. Admin, support and system actor ids stay readable (accountability). Stored rows are already key-scrubbed; nothing is ever unmasked. Besides its `AuditSearched` row, every request writes one `Info` log line with the caller's id, the filter name (not its value), the result and the row count. Set `Cache-Control: no-store`.

- [ ] **Step 3: Smoke** append to `tools/checks/audit.sh`: no token 401, `customer1` 403, `admin1` gets 200 for `?showId=$SHOW` and the body contains `SeatHeld` and does not contain `jwt_claim "$c1" sub`; then `app "SELECT count(*) FROM audit_event WHERE event_type = 'AuditSearched' AND canonical_payload LIKE '%$SHOW%'"` is at least 1.

- [ ] **Step 4: Run** `go test -race ./... && go test -tags integration -p 1 ./...`, `make smoke`. Expected: PASS.

- [ ] **Step 5: Commit** `feat(audit): admin search and booking timeline with masked identifiers` (`docs/project-rules.md` section 2: the two routes and that each request is recorded).

---

### Task 5: Go tracing and metrics (Seat, Waiting Room, Audit)

**Files:**
- Create: `libs/platform/tracing/tracing.go`, `libs/platform/tracing/tracing_test.go`, `services/seat/migrations/0006_outbox_traceparent.sql`, `services/seat/internal/metrics/metrics.go`
- Modify: `libs/platform/httpx/httpx.go`, `services/seat/cmd/seat/main.go`, `services/seat/internal/api/router.go`, `services/seat/internal/outbox/outbox.go`, `services/seat/internal/outbox/relay.go`, `services/seat/internal/hold/{outbox_events.go,handlers.go}`, `services/seat/internal/reserve/reserve.go`, `services/waiting-room/cmd/waiting-room/main.go`, `services/waiting-room/internal/api/router.go`, `services/audit/cmd/audit/main.go`, `services/audit/internal/consume/consume.go`, `deploy/compose/docker-compose.yml`, `go.mod`/`go.sum` of every module that replaces `libs/platform` (`services/seat`, `services/waiting-room`, `services/audit`, `loadtest`)
- Test: `libs/platform/httpx/httpx_test.go`, `services/seat/internal/outbox/{outbox_test.go,relay_test.go}`, `services/seat/internal/reserve/reserve_test.go`, `services/seat/internal/api/router_test.go`

**Interfaces:**
- Produces:
  - `tracing.Init(ctx, service string) (shutdown func(context.Context) error, err error)`: sets the W3C propagator always; installs an OTLP/HTTP batch exporter with `ParentBased(TraceIDRatioBased(OTEL_TRACES_SAMPLER_ARG, default 1))` only when `OTEL_EXPORTER_OTLP_ENDPOINT` is non-empty
  - `tracing.Handler(next http.Handler) http.Handler`: extracts, starts a server span named after `r.Pattern`
  - `tracing.Traceparent(ctx) string` (empty without a valid span), `tracing.Extract(ctx, traceparent string) context.Context`
  - Kafka header `traceparent` on every relayed record; `outbox.traceparent text NULL`
  - `/metrics` on Seat and Waiting Room: `seat_hold_requests_total{outcome}` with outcomes `held|conflict|throttled|unavailable|rejected`, `seat_hold_duration_seconds` (buckets 5, 10, 25, 50, 100, 150, 250, 500, 1000 ms), `seat_reserve_requests_total{outcome}` (`reserved|conflict|unavailable|rejected`), `seat_double_booking_prevented_total`, `seat_hold_events_lost_total`, `seat_feed_dropped_total`, `seat_pg_pool_acquired{pool}`, `waiting_room_joins_total`, `waiting_room_admitted_total`

The envelope does not change: the parent span travels in the outbox column and the Kafka header only.

- [ ] **Step 1: Failing tests**

```go
// httpx_test.go
func TestTraceIDComesFromTheActiveSpan(t *testing.T) {
	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID: trace.TraceID{1, 2, 3}, SpanID: trace.SpanID{4}, TraceFlags: trace.FlagsSampled})
	var got string
	h := Middleware(slog.Default())(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		got, _ = CorrelationFrom(r.Context())
	}))
	req := httptest.NewRequest("GET", "/", nil).WithContext(trace.ContextWithSpanContext(context.Background(), sc))
	h.ServeHTTP(httptest.NewRecorder(), req)
	if got != sc.TraceID().String() {
		t.Fatalf("traceId %q", got)
	}
}
```

Outbox integration test: `Add` under a context carrying a span context whose trace id equals the envelope's `traceId` stores `traceparent`; a different or absent span stores NULL. Relay test: the produced record has header `traceparent` with that value.

Reserve integration test:

```go
func TestDoubleBookingPreventedIsCounted(t *testing.T) {
	f := newFX(t, 4)
	if _, err := f.pool.Exec(context.Background(),
		`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		 VALUES ($1,'A1','other-bk',nextval('ownership_seq'),'PENDING_PAYMENT', now() + interval '10 minutes')`, f.show); err != nil {
		t.Fatal(err)
	}
	before := testutil.ToFloat64(metrics.DoubleBookingPrevented)
	h := f.mustHold("u1", "A1")
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "SEAT_CONFLICT")
	if testutil.ToFloat64(metrics.DoubleBookingPrevented) != before+1 {
		t.Fatal("not counted")
	}
}
```

Also assert a retry of the same booking (the `mine == len(seats)` path, `TestReserveIdempotentRetry`) leaves the counter unchanged. Router test: `GET /metrics` is 200 and contains `seat_hold_requests_total`.

- [ ] **Step 2: Implement tracing.** Dependencies: `go.opentelemetry.io/otel`, `.../sdk`, `.../trace`, `.../exporters/otlp/otlptrace/otlptracehttp` (the standard way to export; no hand-written protocol). `httpx.Middleware` takes the span's trace id first, then the header, then a random one. `main.go` of each service calls `tracing.Init`, defers shutdown, and wraps the handler as `tracing.Handler(api.New(...))`. `outbox.Add` and `AddBatch` write `traceparent` (the hold path captures `tracing.Traceparent(ctx)` into `queued`, a string copy with no I/O). The relay selects the column and adds the header; it starts a `publish` producer span from the extracted parent and puts that span's traceparent in the header. The audit consumer extracts the header and starts an `audit.append` consumer span. Migration: `ALTER TABLE outbox ADD COLUMN traceparent text;`.

- [ ] **Step 3: Implement metrics** with `client_golang` collectors in `services/seat/internal/metrics`. Increment `DoubleBookingPrevented` in `afterInsertError` only when at least one conflicting row belongs to another booking, and log it at `Error` with `alert=double_booking_prevented`, `bookingId`, `showId`. Classify hold outcomes in the handler from `*hold.Error.Status` (409 conflict, 429 throttled, 503 unavailable, other rejected).

- [ ] **Step 4: Compose.** Give `seat`, `waiting-room` and `audit` `OTEL_EXPORTER_OTLP_ENDPOINT: ${OTEL_ENDPOINT:-}` and `OTEL_TRACES_SAMPLER_ARG: ${OTEL_SAMPLE_RATIO:-1}`.

- [ ] **Step 5: Verify** `make lint test`, then `make test-int`. Expected: PASS with no exporter configured. Check the hold path is unchanged: `go test -run TestHold -count=1 ./internal/hold/` in `services/seat` still passes.

- [ ] **Step 6: Commit** `feat(platform,seat): trace propagation and Prometheus metrics for the Go services`

---

### Task 6: Java tracing and metrics (Booking, Payment, Notification)

**Files:**
- Create: `services/booking/src/main/resources/db/migration/V8__outbox_traceparent.sql`, `services/payment/src/main/resources/db/migration/V6__outbox_traceparent.sql`, `services/notification/src/main/resources/db/migration/V4__outbox_traceparent.sql`, `libs/platform/java/src/main/java/dev/seatflow/platform/web/Traces.java` (check the next free version numbers before creating)
- Modify: `libs/platform/java/pom.xml`, `.../web/CorrelationFilter.java`, `.../outbox/{OutboxWriter.java,OutboxRelay.java}`, `.../security/ResourceServerAutoConfiguration.java`, `libs/platform/java/src/test/resources/db/messaging.sql`, `services/booking/src/main/java/dev/seatflow/booking/{payment/PaymentClient.java,seat/SeatClient.java,app/CreateBooking.java}`, `services/notification/.../BookingClient.java`, the three `application.yml`, the three Dockerfiles, `deploy/compose/docker-compose.yml`
- Test: `CorrelationFilterTest`, `OutboxIT`, `OutboxRelayIT`, `ResourceServerTest`

**Interfaces:**
- Produces:
  - `Traces.currentTraceId(): String` (null without a valid span), `Traces.traceparent(String traceId): String` (null unless the current span belongs to `traceId`)
  - `GET /actuator/prometheus` without a token on every Java service
  - Kafka header `traceparent` on relayed records

- [ ] **Step 1: Failing tests.** `CorrelationFilterTest`: inside `Span.wrap(SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault())).makeCurrent()` the MDC `traceId` equals the span's, even with another `traceparent` header. `OutboxIT`: a row written inside such a scope with the same trace id stores `00-<trace>-<span>-01`; outside, NULL. `OutboxRelayIT`: the consumed record carries the header. `ResourceServerTest`: `GET /actuator/prometheus` is 200 without a token and `GET /actuator/env` is still 401.

Run: `mvn -B -pl libs/platform/java -am verify`. Expected: the new tests FAIL.

- [ ] **Step 2: Implement.** `pom.xml`: `io.opentelemetry:opentelemetry-api` and `io.micrometer:micrometer-registry-prometheus` (both versions from the Spring Boot BOM).

```java
public final class Traces {
    public static String currentTraceId() {
        SpanContext span = Span.current().getSpanContext();
        return span.isValid() ? span.getTraceId() : null;
    }

    public static String traceparent(String traceId) {
        SpanContext span = Span.current().getSpanContext();
        if (!span.isValid() || !span.getTraceId().equals(traceId)) {
            return null;
        }
        return "00-" + traceId + "-" + span.getSpanId() + "-" + span.getTraceFlags().asHex();
    }
}
```

`CorrelationFilter`: `traceId = firstNonNull(Traces.currentTraceId(), Ids.fromTraceparent(header), Ids.traceId())`. `OutboxWriter` inserts `Traces.traceparent(envelope.traceId())`. `OutboxRelay.publishBatch` selects the column and adds the header when non-null, sending inside `W3CTraceContextPropagator.getInstance().extract(...).makeCurrent()` so the agent's producer span is a child of the original request. The three HTTP clients set their hand-made `traceparent` header only when `Traces.currentTraceId() == null`, so the agent is the single source when it runs. Permit `GET /actuator/prometheus` beside the health matchers; set `management.endpoints.web.exposure.include: health,prometheus` in the three services. The metrics hold counts only, and the ports are loopback.

- [ ] **Step 3: Agent.** In each Java Dockerfile build stage:

```dockerfile
# Floor 2.20.0; take the newest 2.x on Maven Central. It must not be older than the opentelemetry-api the Boot BOM resolves.
ARG OTEL_AGENT_VERSION=2.20.0
RUN mvn -B -q dependency:copy -Dartifact=io.opentelemetry.javaagent:opentelemetry-javaagent:${OTEL_AGENT_VERSION} \
    -DoutputDirectory=/agent -Dmdep.stripVersion=true
```

and in the run stage `COPY --from=build /agent/opentelemetry-javaagent.jar /app/otel.jar`. Compose, per Java service:

```yaml
      JAVA_TOOL_OPTIONS: "-javaagent:/app/otel.jar -XX:MaxRAMPercentage=60 -XX:+UseSerialGC -Xss512k"
      OTEL_JAVAAGENT_ENABLED: ${OTEL_JAVA_ENABLED:-false}
      OTEL_SERVICE_NAME: booking        # payment, notification
      OTEL_EXPORTER_OTLP_ENDPOINT: ${OTEL_ENDPOINT:-}
      OTEL_EXPORTER_OTLP_PROTOCOL: http/protobuf
      OTEL_METRICS_EXPORTER: none
      OTEL_LOGS_EXPORTER: none
```

The `ledger-service` and `gateway-simulator` keep the old `JAVA_TOOL_OPTIONS` anchor: move the agent flag into a second anchor used by the three SeatFlow services only.

- [ ] **Step 4: Verify** `mvn -B verify`, `make up && make smoke` (all services healthy with the agent disabled). Start once with `OTEL_JAVA_ENABLED=true make up` and record `docker stats --no-stream` for booking, payment and notification; if any is above 85% of `mem_limit`, raise that limit and note it in the commit body.

- [ ] **Step 5: Commit** `feat(platform): trace propagation and Prometheus metrics for the Java services`

---

### Task 7: The `obs` Compose profile

**Files:**
- Create: `deploy/compose/obs/{otel-collector.yaml,tempo.yaml,prometheus.yml}`, `deploy/compose/obs/grafana/provisioning/datasources/datasources.yaml`, `tools/checks/obs.sh`
- Modify: `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example`, `Makefile` (`env`, `up-obs`, `smoke-obs`, `down`/`reset`/`ps`/`logs` include `--profile obs`, `lint` validates the profile), `tools/lib.sh`, `services/audit/internal/api` (links), `docs/project-rules.md`

**Interfaces:**
- Consumes: OTLP from Tasks 5 and 6, `/metrics` and `/actuator/prometheus`.
- Produces:
  - `make up-obs` (core plus `obs`, tracing on), `make smoke-obs`
  - Grafana `127.0.0.1:${GRAFANA_HOST_PORT:-3000}`, Prometheus `127.0.0.1:${PROMETHEUS_HOST_PORT:-9090}`; Loki, Tempo and the collector publish nothing
  - Datasource uids `prometheus`, `loki`, `tempo`
  - Audit `Item.links{trace, logs}` when `GRAFANA_BASE_URL` is set

- [ ] **Step 1: Failing check** `tools/checks/obs.sh`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "obs:"
PROM="http://127.0.0.1:${PROMETHEUS_HOST_PORT:-9090}"
GRAF="http://127.0.0.1:${GRAFANA_HOST_PORT:-3000}"
gq() { curl -fsS -m 15 -u "admin:$GRAFANA_ADMIN_PASSWORD" "$GRAF$1"; }
cid="obs-$(uuid)"; tid="$(js 'process.stdout.write(require("crypto").randomBytes(16).toString("hex"))')"
curl -sS -m 15 -o /dev/null -H "X-Correlation-Id: $cid" -H "traceparent: 00-$tid-0000000000000001-01" "$BOOKING_URL/v1/bookings"
sleep 20
for job in seat waiting-room booking payment notification audit; do
  assert_eq "prometheus scrapes $job" "1" \
    "$(curl -fsS "$PROM/api/v1/query?query=up%7Bjob%3D%22$job%22%7D" | jget data.result.0.value.1)"
done
loki_has() {
  curl -fsS -m 15 -u "admin:$GRAFANA_ADMIN_PASSWORD" -G "$GRAF/api/datasources/proxy/uid/loki/loki/api/v1/query_range" \
    --data-urlencode "query={service_name=~\".+\"} |= \"$cid\"" | grep -q "$cid"
}
assert_succeeds "loki has the request log" loki_has
assert_succeeds "tempo has the trace" gq "/api/datasources/proxy/uid/tempo/api/traces/$tid"
finish
```

- [ ] **Step 2: Compose services**, all `profiles: ["obs"]`, images pinned by digest (the tags below are a floor; take a newer patch if one exists):

| Service | Image line | `mem_limit` | Notes |
|---|---|---|---|
| otel-collector | `otel/opentelemetry-collector-contrib:0.115.0` | 192m | `user: "0:0"`, mounts `/var/lib/docker/containers:/var/lib/docker/containers:ro` |
| tempo | `grafana/tempo:2.6.1` | 256m | 24 h retention, volume `tempodata` |
| loki | `grafana/loki:3.3.2` | 256m | built-in single-binary config, volume `lokidata` |
| prometheus | `prom/prometheus:v3.0.1` | 256m | `--storage.tsdb.retention.time=24h` |
| grafana | `grafana/grafana:11.4.0` | 256m | `GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:?run make env}`, `GF_USERS_ALLOW_SIGN_UP: "false"` |

`make env` appends a random `GRAFANA_ADMIN_PASSWORD` (the `hex` helper already in the recipe) when absent. `up-obs`:

```make
up-obs: env ## core plus observability (tracing on); add --profile ledger by hand only if memory allows
> OTEL_ENDPOINT=http://otel-collector:4318 OTEL_JAVA_ENABLED=true GRAFANA_BASE_URL=http://localhost:3000 \
>   $(COMPOSE) --profile core --profile obs up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh
```

- [ ] **Step 3: Collector config**

```yaml
receivers:
  otlp:
    protocols:
      http: { endpoint: 0.0.0.0:4318 }
      grpc: { endpoint: 0.0.0.0:4317 }
  filelog:
    include: [/var/lib/docker/containers/*/*-json.log]
    include_file_path: false
    start_at: end
    operators:
      - { type: json_parser, id: docker }                       # {"log": "...", "time": "..."}
      - { type: filter, expr: 'not (attributes.log matches "^[{]")' } # keep JSON lines only
      - { type: json_parser, parse_from: attributes.log }
      - { type: filter, expr: 'attributes.service == nil' }      # only SeatFlow services log "service"
      - { type: move, from: attributes.log, to: body }
      - { type: move, from: attributes.service, to: 'resource["service.name"]' }
processors:
  memory_limiter: { check_interval: 1s, limit_mib: 150 }
  batch: {}
exporters:
  otlp/tempo: { endpoint: tempo:4317, tls: { insecure: true } }
  otlphttp/loki: { endpoint: http://loki:3100/otlp }
service:
  pipelines:
    traces: { receivers: [otlp], processors: [memory_limiter, batch], exporters: [otlp/tempo] }
    logs:   { receivers: [filelog], processors: [memory_limiter, batch], exporters: [otlphttp/loki] }
```

If the container log directory is not readable under Docker Desktop (the check "loki has the request log" fails and the collector logs `no files match`), replace the `filelog` receiver with Grafana Alloy `loki.source.docker` on the Docker socket mounted read-only, and record in the commit body that the socket mount gives that container control of the Docker daemon on the dev machine.

Tempo: OTLP gRPC receiver on 4317, local storage under `/var/tempo`. Prometheus: `scrape_interval: 5s`, `rule_files: [/etc/prometheus/alerts.yml]` (file added in Task 8; create it here with `groups: []`), static jobs `seat:8080/metrics`, `waiting-room:8080/metrics`, `audit:8080/metrics`, `booking|payment|notification:8080/actuator/prometheus`, job names as in the check.

Grafana datasources: Prometheus, Loki, Tempo with the uids above; Loki `derivedFields` turning `"traceId":"([0-9a-f]{32})"` into a Tempo link; Tempo `tracesToLogsV2` to Loki filtered by trace id.

- [ ] **Step 4: Audit links.** When `GRAFANA_BASE_URL` is non-empty, `Item.links.trace` and `.logs` are Grafana Explore URLs built with `url.Values` from the row's `traceId` (only when it matches `^[0-9a-f]{32}$`). Table test: valid id gives two URLs under the base; an invalid id or empty base gives no `links`. Compose passes `GRAFANA_BASE_URL: ${GRAFANA_BASE_URL:-}` to `audit`.

- [ ] **Step 5: Verify** `make up-obs && make smoke-obs`. Expected: all pass. In Grafana Explore, open the trace of one checkout (needs `--profile ledger` too): spans from booking, seat, payment and audit share one trace id. Record `docker stats --no-stream`.

- [ ] **Step 6: Commit** `feat(obs): observability profile with logs, traces and metrics` (`docs/project-rules.md` section 7: `make up-obs`, ports, memory).

---

### Task 8: Dashboard and the three alerts

**Files:**
- Create: `deploy/compose/obs/alerts.yml`, `deploy/compose/obs/alerts_test.yml`, `deploy/compose/obs/grafana/provisioning/dashboards/dashboards.yaml`, `deploy/compose/obs/grafana/dashboards/seat-contention.json`
- Modify: `deploy/compose/docker-compose.yml` (mounts), `services/audit/internal/consume/consume.go` or `cmd/audit/main.go` (business counter), `tools/checks/obs.sh`, `Makefile` (`test-alerts`, part of `lint` when Docker is available)

**Interfaces:**
- Consumes: metrics of Tasks 2, 3, 5 and the existing `saga_stuck_current{step}`, `booking_alerts_total{type}`.
- Produces: `audit_business_events_total{type}` added to the audit service (increment per appended `EVENT` row, label is the event type), so business panels need no new Java counters.

- [ ] **Step 1: Failing rule tests** `alerts_test.yml`:

```yaml
rule_files: [alerts.yml]
evaluation_interval: 1m
tests:
  - interval: 1m
    input_series:
      - { series: 'audit_chain_breaks{job="audit"}', values: '0 0 1 1 1' }
      - { series: 'seat_double_booking_prevented_total{job="seat"}', values: '0 0 1 1 1' }
      - { series: 'saga_stuck_current{job="booking",step="CONFIRM_SEATS"}', values: '0 1 1 1 1 1 1 1 1' }
    alert_rule_test:
      - { eval_time: 1m, alertname: AuditChainBroken, exp_alerts: [] }
      - eval_time: 3m
        alertname: AuditChainBroken
        exp_alerts:
          - exp_labels: { severity: critical }
            exp_annotations: { summary: "Audit trail has a break, a gap or a conflict, or has not been verified for 15 minutes" }
      - eval_time: 3m
        alertname: DoubleBookingAttempt
        exp_alerts:
          - exp_labels: { severity: critical }
            exp_annotations: { summary: "The seat_booking key refused a second owner: the Redis hold layer let two through" }
      - { eval_time: 3m, alertname: StuckBookings, exp_alerts: [] }
      - eval_time: 7m
        alertname: StuckBookings
        exp_alerts:
          - exp_labels: { severity: warning }
            exp_annotations: { summary: "Bookings have a saga step past its recovery deadline" }
```

`make test-alerts`: `docker run --rm -v "$(CURDIR)/deploy/compose/obs:/r" -w /r --entrypoint promtool <the pinned prometheus image> test rules alerts_test.yml` (use `MSYS_NO_PATHCONV=1` under Git Bash). Expected: FAIL.

- [ ] **Step 2: Rules**

```yaml
groups:
  - name: seatflow
    rules:
      - alert: AuditChainBroken
        expr: >
          max(audit_chain_breaks) > 0
          or sum(increase(audit_events_appended_total{kind=~"GAP|CONFLICT"}[15m])) > 0
          or time() - max(audit_last_verify_success_timestamp_seconds) > 900
        labels: { severity: critical }
        annotations: { summary: "Audit trail has a break, a gap or a conflict, or has not been verified for 15 minutes" }
      - alert: DoubleBookingAttempt
        expr: sum(increase(seat_double_booking_prevented_total[5m])) > 0
        labels: { severity: critical }
        annotations: { summary: "The seat_booking key refused a second owner: the Redis hold layer let two through" }
      - alert: StuckBookings
        expr: sum(saga_stuck_current) > 0
        for: 5m
        labels: { severity: warning }
        annotations: { summary: "Bookings have a saga step past its recovery deadline" }
```

`max`/`sum` drop the labels so each alert has exactly the `severity` label the test expects. Run `make test-alerts`. Expected: PASS. Alerts show in Prometheus and Grafana; there is no Alertmanager or notification channel.

- [ ] **Step 3: Dashboard** "Seat contention", provisioned, refresh 5 s:

| Row | Panel | PromQL |
|---|---|---|
| Contention | Hold requests per second by outcome | `sum by (outcome) (rate(seat_hold_requests_total[1m]))` |
| | Hold conflict ratio | `sum(rate(seat_hold_requests_total{outcome="conflict"}[1m])) / sum(rate(seat_hold_requests_total[1m]))` |
| | Hold p50 / p95 / p99, red line at 0.150 | `histogram_quantile(0.99, sum by (le) (rate(seat_hold_duration_seconds_bucket[1m])))` (and 0.5, 0.95) |
| | Reservations by outcome | `sum by (outcome) (rate(seat_reserve_requests_total[1m]))` |
| | Double bookings prevented (stat) | `sum(seat_double_booking_prevented_total) or vector(0)` |
| | Seat DB connections in use | `seat_pg_pool_acquired` |
| | Lost hold events and dropped feed messages | `rate(seat_hold_events_lost_total[1m])`, `rate(seat_feed_dropped_total[1m])` |
| | Waiting room joins and admissions | `rate(waiting_room_joins_total[1m])`, `rate(waiting_room_admitted_total[1m])` |
| Business | Bookings created / confirmed / failed / expired per minute | `sum by (type) (increase(audit_business_events_total{type=~"BookingCreated\|BookingConfirmed\|BookingFailed\|BookingExpired"}[1m]))` |
| | Payments settled and failed | same with `PaymentSettled\|PaymentFailed` |
| | Cancellations and refunds settled | same with `BookingCancelled\|RefundSettled` |
| | Stuck saga steps | `sum by (step) (saga_stuck_current)` |
| | Audit pending events and breaks | `audit_pending_events`, `audit_chain_breaks` |
| Alerts | Alert list | Grafana alert list of the Prometheus datasource |

Add to `tools/checks/obs.sh`: `gq "/api/search?query=Seat%20contention"` contains the title, and `curl -fsS "$PROM/api/v1/rules"` lists exactly three rule names.

- [ ] **Step 4: Verify** `make up-obs && make smoke-obs`, then `make audit-demo HOLD=150` and watch `AuditChainBroken` go to firing; after the restore it clears with the next verification.

- [ ] **Step 5: Commit** `feat(obs): seat contention dashboard and three alerts`

---

### Task 9: End-to-end acceptance and documentation

**Files:**
- Create: `tests/e2e-checkout/src/test/java/dev/seatflow/e2e/AuditTrailIT.java` (match the package of the existing cases)
- Modify: `tests/e2e-checkout` support classes (audit base URL, admin token), `docker-compose.e2e.yml`, `README.md`, `docs/project-rules.md`, `docs/deferred-scope.md`, `services/audit/internal/store` if a defect is found

**Interfaces:**
- Consumes: `GET /admin/v1/audit/bookings/{id}/timeline`, `/audit -verify`.

- [ ] **Step 1: Failing test.** Run one confirmed checkout with the existing e2e support, then poll the timeline as `admin1` for up to 90 s until it contains, at least, `BookingCreated`, `SeatsReserved`, `PaymentInitiated`, `LedgerTransactionPosted`, `PaymentSettled`, `SeatsConfirmed`, `BookingConfirmed`. Assert: per `(producer, aggregateId)` the `aggregateSeq` values increase with `chainIndex`; no item has `kind` other than `EVENT`; the body does not contain the customer's `sub` or e-mail; every item from the request chain carries a 32-hex `traceId`. A second case cancels and waits for `CancellationDecided`, `SeatsReleased`, `RefundSettled`, `BookingRefunded` or `BookingCancelled`.

- [ ] **Step 2: Run** `make test-e2e`. Expected: PASS; afterwards `/audit -verify` in the e2e project exits 0 (add it as a line of `e2e-run` after the checkout tests).

- [ ] **Step 3: One load observation.** With the loadtest override and `obs` off, run `make loadtest` as `loadtest/README.md` describes, then record `audit_pending_events` returning to 0, the number of `GAP` rows (expected 0) and `seat_hold_events_lost_total`. A non-zero loss is reported in the README, not hidden.

- [ ] **Step 4: Documents.** `README.md`: audit, `make audit-demo`, `make up-obs`, one screenshot path for the dashboard. `docs/project-rules.md`: sections 2 (audit built, routes), 6 (`deploy/compose/obs`, `tools/demo`), 7 (commands, ports, `GRAFANA_ADMIN_PASSWORD`), 10. `docs/deferred-scope.md`: check the sub-project 4 table against what was built and add any new cut.

- [ ] **Step 5: Commit** `test(e2e): audit trail of a checkout; docs: sub-project 4 as built`

---

## Spec coverage

| Requirement | Task |
|---|---|
| Consumes all topics and admin actions | 2 |
| Per `(producer, aggregateId)` chains, buffering, `GAP` records, hash formula | 1 |
| Signed checkpoints outside the database, scheduled verifier, alert on break | 3, 8 |
| INSERT/SELECT-only role | 1, 2 |
| Hand-edited row is caught | 3 |
| Search by booking, show, user, correlation id; trace a booking | 4 |
| Admin searches are themselves audited, fail closed | 4 |
| PII masked | 1 (scrub), 4 |
| `traceId` links audit to logs and traces | 5, 6, 7 |
| Loki, Tempo, Prometheus, Grafana, OTel in `obs` | 7 |
| Dashboard and three alerts | 8 |
| Cuts (unmask, search by seat/time/type, DLQ replay, admin UI, other dashboards and alerts) | `docs/deferred-scope.md` |

## Known limits (accepted)

- A chain's last events, if lost, are not noticed: a gap needs a later event.
- The checkpoint file sits in a Docker volume on the same machine. Rolling back both the database and the file is not detected.
- `recorded_at` is not covered by the hash.
- Kafka keeps events for the broker default of 7 days; audit down longer than that records gaps.
- Gap sweeping and verification scan whole tables; fine at project scale.
- Sweep-driven work is traced under a new span tree; the envelope keeps the booking's original trace id.
- A request with no valid token is logged only, not recorded in the chain.

## Owner decisions (2026-12-13)

1. Seat hold events stay droppable, so the audit trail of holds is best effort. A durable version would add a Postgres write to the hold path.
2. Admin and support actor ids are shown unmasked; customer ids are masked.
3. Admin searches and timeline requests are recorded in the hash-chained audit trail (who, which request, parameters without personal data, result) as well as logged. They fail closed (Task 4).
4. Notification publishes no event, so the timeline has no "mail sent" step.
5. Producer names stay as they are (`seat`, `booking`, `payment-service`).
6. `obs` runs together with the ledger only for short demos.
