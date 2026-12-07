# RFC 0002: Booking and Payment Saga

- Status: Draft (revision 3), 2026-12-07: revision 2 with its review findings applied and owner decisions D9 to D18; the findings of the revision 3 re-review are applied too. Gate for sub-project 3 (Booking, Payment, Notification, Ledger integration). Not accepted until re-reviewed; no owner question is open (section 17). Text marked **provisional** is a design choice of this revision that the owner may still change.
- Authority: owner decisions of 2026-12-07 (section 2), then design spec rev 4 (`docs/design/2026-12-06-booking-engine-design.md`), project-rules.md, RFC 0001 (with errata 1-5 and amendment 1) and the Seat Service as built (`services/seat`).
- Scope: checkout, cancellation, refund and show-cancel sagas; booking, payment, refund and wallet state machines; tickets; contracts of Booking, Payment, Notification; the provider changes to `services/ledger` (ledger-service, gateway-simulator and the provider's admin view). Out of scope: Catalog internals, Audit internals, website, admin console, Kubernetes, chaos.
- Companion: RFC 0003 gets one row per row of section 12 when this RFC is accepted. Every test named here is **pending**: nothing in this RFC has been built or run.

## 1. Problem

A customer who holds seats must pay and receive a ticket, with these properties in priority order:

1. A ticket exists only if the Ledger recorded the payment (invariant 2).
2. Money taken for a seat the customer cannot get is refunded in full, automatically and tracked.
3. No step is lost or doubled by a crash, duplicate, reordering or timeout (invariants 6, 7, 8).
4. A stuck refund never blocks inventory.
5. Total refunds never exceed the payment, enforced in Payment and atomically in the Ledger (invariant 9).

## 2. Owner decisions (2026-12-07, not reopened)

| # | Decision |
|---|---|
| P | The Ledger is a **payment provider** ("Razorpay + bank"). SeatFlow uses it only through a public API with a secret API key; it reports results by **signed webhook**. No shared database, queue or topic. It is SeatFlow's own fork at `services/ledger` (import commit `26ac55f`, renumbered by the history rewrite of 9.8 step 5), separate from the owner's main Ledger. |
| P2 | The Ledger gets a merchant payments API (create, status, refund) reusing its posting logic. Customers pay by **card or wallet**; refunds return to the source. SeatFlow Payment republishes provider results onto its own Kafka. There is no `ledger.events` topic and no Kafka bridge. |
| D1 | Cancellation at exactly 48 h or 12 h before the show gives 75%; at exactly 4 h gives 50%. |
| D2 | An admin may cancel a single booking with a 100% refund: reason required, audited with the admin's identity, only if no ticket was scanned. |
| D3 | Door scanning uses the existing `support` role. |
| D4 | The browser tokenizes cards directly at the gateway-simulator (only that route is public; CORS allow-list, rate limit). No SeatFlow service sees a card number. |
| D6 | Venue cancels after the customer already cancelled: a second refund of the remaining fee, key `refund:{bookingId}:topup`. |
| D7 | Seat keeps the hold when `ReserveSeats` fails transiently before commit; hold TTL unchanged (RFC 0001 amendment 1). |
| D8 | Contract tests use shared fixture files, not Pact. |
| D9 | Cancel is "save, then free": Booking commits the decision, then immediately releases the seat (idempotent, retried and alerted while `CANCELLATION_PENDING`), then marks `CANCELLED`. The refund never gates the release. |
| D10 | Remove the Ledger's customer web pages, `fx-service` and `holds-service`. Keep an admin web view in the Ledger (transactions, accounts, reconciliation) with its own admin login. It shows the customer's name and email: Payment sends them in the provider create request, and each refund says who cancelled. Invariant 11 binds: masked by default, unmask needs the admin role and is recorded, never in logs, events or webhooks, no card data. |
| D11 | Run the old chaos scripts once on the untouched baseline, then write new, smaller failure tests for the kept payment path. They must pass before SeatFlow integrates with the Ledger. The old scripts may be removed after the baseline run. |
| D12 | Before the first push of `main`: demo passwords move to `.env` and the unpushed commits are rewritten so the literals are in no commit. Nothing on `origin` changes; no force-push. |
| D13 | The kept Ledger modules move to Spring Boot 4.1 after pruning and before payment features, time-boxed; fallback is a dated written scan exception. |
| D14 | Wallet: top-up ₹100 to ₹10,000, balance at most ₹20,000, configurable. Applies to top-ups only (never blocks a refund to wallet), enforced atomically in the provider, counting pending top-ups, before card capture. The FX escalation is dropped. |
| D15 | A posted record with a wrong amount or currency never confirms: after the authenticated status query verifies it, refund automatically exactly what was taken, release the seats, alert. |
| D16 | Tickets can be scanned from 2 h before show start to 4 h after, configurable. |
| D17 | A show cancellation refunds 100% to every booking, scanned or not. The single-booking admin cancel (D2) still needs unscanned tickets. |
| D18 | A cached refund policy is usable while Payment is down only if it is less than 24 h old; otherwise new bookings are refused until Payment is back. |

## 3. Terminology

| Term | Meaning |
|---|---|
| provider | the Ledger deployment: `ledger-service`, `gateway-simulator`, their own Postgres. |
| merchant | SeatFlow, as the provider sees it. |
| paise | integer minor unit of INR. SeatFlow says `amountPaise`, the provider `amountMinor`. INR only. |
| customerRef | the Keycloak `sub`; the provider's wallet owner. The only other personal data that crosses the boundary is the customer's name and email on create requests (D10, 9.9). |
| `reservedUntil` | Seat's reservation deadline (Postgres clock). |
| `payBy` | `reservedUntil - 60 s` (`booking.pay-margin`). No capture may happen after it; the provider receives it as `captureBy`. |
| flag lead | 45 s (`booking.flag-lead`). At `reservedUntil - lead` Booking asks Seat to keep an unfinished reservation. |
| `unknownDeadline` | `reservedUntil + RESERVE_HARD_CAP (15 min) - 60 s`. |

All of these are configuration.

## 4. Boundaries and data

```
Browser --card number--> gateway-simulator /v1/card-tokens   (public, publishable key)
Browser --JWT--> Booking --service JWT--> Payment --API key--> ledger-service --internal--> gateway-simulator
                 Booking --service JWT--> Seat             Payment <--signed webhook-- ledger-service
Kafka: booking.events, payment.events, seat.events, catalog.events (SeatFlow only)
```

| Component | Decides | Never does |
|---|---|---|
| Booking | lifecycle, price and policy snapshot, cancel decision, tickets, Seat calls, sagas | call the provider; read another schema |
| Payment | `payment`, `refund`, `wallet_topup`, refund policy store, provider calls, webhook receipt | confirm a booking; touch seats |
| Notification | mail via MailHog, dedupe | touch bookings or money |
| ledger-service | merchants, provider payments/refunds/top-ups, wallets, double-entry postings, refund cap, webhooks, admin view API | know SeatFlow beyond opaque `reference`, `metadata`, and the name, email and "cancelled by" label shown to its admin |
| gateway-simulator | card tokens, authorize, capture, void, refund, failure injection | the Ledger's accounts |

### 4.1 SeatFlow tables

Each service keeps its own schema and owner/app roles (already created by `deploy/compose/postgres/init/01-roles-and-schemas.sh`). All amounts `bigint` paise, timestamps `timestamptz`.

**booking**

| Table | Key columns |
|---|---|
| `booking` | `booking_id` PK; `user_id`; `contact_name`, `contact_email` (JWT `name` and `email` claims; PII, never in events or logs); `show_id`, `show_version`, `show_starts_at`, `venue_tz`; `amount_paise`, `currency`; `hold_id`, fencing; `status`, `status_reason`; `reserve_deadline` (computed once at creation); `reserved_until`, `pay_by`; `payment_method`, `card_token` (opaque; nulled once Payment accepts or the booking ends); `payment_requested_at`; `seat_flagged_at`; `payment_id`; `payment_settled_at` (first `PaymentSettled` processed); `refund_status`, `topup_refund_status` (display mirrors); `refund_policy_snapshot jsonb`; `cancellation jsonb` (written once); `idempotency_key`, `request_hash`; `version`. Unique `(user_id, idempotency_key)`. |
| `booking_seat` | `(booking_id, seat_id)` PK; `price_paise`, `tier`, `ownership_version`. |
| `saga_state` | `booking_id` PK; `saga` (`CHECKOUT`, `CANCEL`, `COMPENSATE`); `step`, `last_ok_step`; `status` (`ACTIVE`, `DONE`, `STUCK`); `retry_count`, `next_retry_at`, `last_error_code`; `compensation_status`; `lease_owner`, `lease_expires_at`; `deadline_at`; `version`. |
| `ticket` | `ticket_id` PK (random UUID); `booking_id`, `show_id`, `seat_id`; `status` (`UNUSED`, `REDEEMED`, `VOID`); `redeemed_at`, `redeemed_by`, `redeem_key`; unique `(booking_id, seat_id)`. |
| `show_snapshot` | `show_id` PK; `show_version`, `status`, `starts_at_utc`; `invalidated_below_version` (version of the latest cancellation or start-time change; only ever raised). |
| `processed_event`, `outbox`, `aggregate_seq` | outbox and sequence copy Seat's shape; `processed_event (consumer, event_id)`. |

**payment**

| Table | Key columns |
|---|---|
| `payment` | `payment_id` PK; `booking_id` unique; `user_id`; `method` (`CARD`, `WALLET`); `card_token`, `contact_name`, `contact_email` (all nulled on a terminal state, and by P10); `amount_paise`; `pay_by`; `status`; `failure_code`; `provider_payment_id`; `ledger_txn_id`; `settled_via` (`WEBHOOK`, `STATUS_QUERY`); `refunded_paise`, `refund_reserved_paise` (check: sum <= `coalesce(posted_paise, amount_paise)`); `refund_on_settle`; `posted_paise`, `posted_currency` (only for a mismatched posting, D15); `verify_due_at`; `escalated_at`, `escalation_reason`; retry and lease columns; `version`. |
| `refund` | `refund_id` PK; `payment_id`, `booking_id`; `kind` (`PRIMARY`, `TOPUP`), unique `(booking_id, kind)`; `reference` unique (`refund:{bookingId}` or `...:topup`); `amount_paise` (always computed by Payment), `requested_paise` (as asked, for audit only), `reserved_paise` (the part counted in `payment.refund_reserved_paise`), `fee_paise`, `slab_percent`, `trigger`; `status`, `escalation_reason`; `provider_refund_id`, `ledger_txn_id`; retry and lease columns; `escalated_at`; `version`. |
| `booking_flag` | tombstone: `booking_id` PK; `reason`; `payment_id` (aggregate for the answer when no payment exists). Written on `BookingCompensating`, `BookingExpired`, `BookingFailed`. |
| `topup_request` | parked D6 top-up: `booking_id` PK; event, actor and correlation ids. Consumed when the `PRIMARY` refund is created. |
| `admin_request` | `(admin_id, idempotency_key)` PK; `request_hash`; stored response (admin refund retry, void retry, policy publish). |
| `wallet_topup` | `topup_id` PK; `user_id`, `idempotency_key` unique per user; `amount_paise`; `card_token`, `contact_name`, `contact_email` (nulled on terminal state); `status`; `provider_topup_id`; retry and lease columns; `version`. |
| `refund_policy` | versioned, append-only; one active. |
| `webhook_quarantine` | authentic but unmatched notifications, raw body, reason. |
| `processed_event`, `outbox`, `aggregate_seq` | as above. |

**notification**: `notification(booking_id, kind)` unique, attempts; `processed_event`.

Only the state machine classes write a `status` column (`NoDirectStatusWriteArchTest`).

### 4.2 Pricing port

Catalog arrives in sub-project 5. Booking defines `ShowPricingPort.get(showId)` -> `{showVersion, status, startsAtUtc, venueTz, currency, tiers, seatTiers}`; sub-project 3 uses a fixture file, sub-project 5 implements `GET /internal/v1/shows/{showId}/pricing` with that shape.

## 5. State machines

Rules for every machine:

- A transition is one local transaction: `UPDATE ... WHERE id=? AND status=? AND version=?`, plus outbox rows, plus the inbox row for event triggers. Zero rows means another worker won: re-read and re-evaluate.
- Remote calls are idempotent **steps** run after commit by a lease holder.
- Cell codes: a transition id; `-` stale or irrelevant (acknowledge, count); `!` should be impossible (3 attempts, then DLQ, alert); `409` API rejection; `D` deferred (the sweep re-evaluates later); `m` update display mirror only (a mirror never moves backwards from `SETTLED`).
- **Uncertainty never compensates.** Only a definitive answer or a passed hard deadline does.
- Table tests assert that every (state, trigger) pair matches these grids (`BookingTransitionTableTest`, `PaymentTransitionTableTest`, `RefundTransitionTableTest`, `TopupTransitionTableTest`, `ProviderPaymentTransitionTableTest`).

### 5.1 Booking

States: PE `PENDING`, RS `RESERVING_SEATS`, AP `AWAITING_PAYMENT`, PU `PAYMENT_UNKNOWN`, CS `CONFIRMING_SEATS`, CO `CONFIRMED`, FS `FAILED_SEATS_UNAVAILABLE`, FP `FAILED_PAYMENT`, CM `COMPENSATING`, RP `REFUND_PENDING`, RD `REFUNDED`, CP `CANCELLATION_PENDING`, CA `CANCELLED`, EX `EXPIRED`.

Terminal for the checkout: FS, FP, EX, CA, RD. FS, FP and EX are left only when money turns out to have moved (B16, B20, B22).

| Id | Transition | Guard and effects | Events |
|---|---|---|---|
| B1 | create -> PE | 6.2 | `BookingCreated` |
| B2 | PE -> RS | step `RESERVE_SEATS` | |
| B3 | RS -> AP | Seat 200, same seat set, `reservedUntil - now > pay-margin`; store versions and deadlines | `BookingAwaitingPayment` |
| B4 | RS -> FS | definitive Seat rejection, seat-set mismatch, too little time left, or `reserve_deadline` passed; release if versions are known | `BookingFailed` |
| B5 | AP (stays) | owner, `now < pay_by`, show not invalidated (7.4); sets `payment_requested_at`; step `START_PAYMENT` | `PaymentRequested` |
| B6 | AP, PU -> CS | `PaymentSettled` matches booking, amount, currency, without `refundForced`; sets `payment_settled_at`; step `CONFIRM_SEATS` | |
| B7 | AP, PU -> FP | `PaymentFailed`, or a payment-create answer in the closed list of 6.4; release | `BookingFailed` |
| B8 | AP -> PU | `PaymentOutcomeUnknown`, or `payment_requested_at` set and `now >= reservedUntil - flag-lead` | `PaymentUnknown` (once; sets `seat_flagged_at`) |
| B9 | AP -> EX | no payment requested and (`SeatsExpired` or `now > reservedUntil + 30 s`); release | `BookingExpired` |
| B10 | AP -> EX | show cancelled, no payment requested; release | `BookingExpired` |
| B11 | AP, PU -> CM | show cancelled, payment in flight; release | `BookingCompensating` |
| B12 | AP, PU -> CM | `SeatsExpired` with a payment requested (seats are gone) | `BookingCompensating` |
| B13 | PU -> CM | `now >= unknownDeadline`; release | `BookingCompensating` |
| B14 | CS -> CO | Seat confirm 200 or `SeatsConfirmed`, **and** the show not invalidated (re-checked in this transaction with `FOR SHARE` on `show_snapshot`); same tx inserts tickets | `BookingConfirmed`, `TicketsIssued` |
| B15 | CS -> CM | Seat 409 `RESERVATION_LOST` | `BookingCompensating` |
| B16 | AP, PU, FS, FP, EX -> CM | `PaymentMismatched` (D15); or money settled for a dead booking or payment (`refundForced`); or a `PaymentSettled` with the wrong amount or currency (defence in depth). Sets `payment_settled_at`; release from AP and PU; alert | `BookingCompensating` |
| B17 | CO -> CP | customer cancel (7.2) | `CancellationDecided`, `RefundRequested` |
| B18 | CO -> CM | show cancelled or rescheduled, or admin cancel (D2); tickets `VOID`; release `CANCELLED` | `BookingCompensating` |
| B19 | CP -> CA | Seat release 200 or `SeatsReleased` | `BookingCancelled` |
| B20 | CM, FS, FP, EX -> RP | `RefundCreated` | |
| B21 | CM -> FP | `PaymentFailed` (nothing was taken) and `payment_settled_at` is null, else `-` | `BookingFailed` |
| B22 | CM, RP, FS, FP, EX -> RD | `RefundSettled` | `BookingRefunded` |
| B23 | CP, CA (stays) | show cancelled after a policy cancel with `fee > 0`, not yet requested (D6) | `RefundTopUpRequested` |
| B24 | CS -> CM | Seat confirm 200 or `SeatsConfirmed`, but the show is invalidated (7.4): no tickets; release `CANCELLED` | `BookingCompensating` |

**Seat flag rule.** Seat skips expiry only while it has the `PaymentUnknown` flag, and confirms a late row that has not been deleted (verified in `reserve/confirm.go`). So: (a) a booking in CS past `reservedUntil - flag-lead` also emits `PaymentUnknown`; (b) the flag is **never** cleared while a confirm is pending (B14's `BookingConfirmed` clears it); (c) every other exit of a flagged booking toward failure or compensation (B7, B11, B12, B13, B15, B16, B24) emits `PaymentResolved` (`FAILED` or `ABANDONED`) in the same transaction.

**Trigger x state grid**

| Trigger \ state | PE | RS | AP | PU | CS | CO | FS | FP | CM | RP | RD | CP | CA | EX |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| reserve start | B2 | - | - | - | - | - | - | - | - | - | - | - | - | - |
| reserve 200 | ! | B3 | - | - | - | - | - | - | - | - | - | - | - | - |
| reserve rejected / deadline | - | B4 | - | - | - | - | - | - | - | - | - | - | - | - |
| pay (API) | 409 | 409 | B5 | - | - | - | 409 | 409 | 409 | 409 | 409 | 409 | 409 | 409 |
| `PaymentSettled` match | ! | ! | B6 | B6 | - | - | B16 | B16 | - | - | - | - | - | B16 |
| `PaymentMismatched`, or `PaymentSettled` mismatched or `refundForced` | ! | ! | B16 | B16 | ! | ! | B16 | B16 | - | - | - | ! | ! | B16 |
| `PaymentFailed` / create rejected | ! | ! | B7 | B7 | ! | ! | - | - | B21 | - | - | ! | ! | - |
| `PaymentOutcomeUnknown` | ! | ! | B8 | - | - | - | - | - | - | - | - | - | - | - |
| flag-lead timer | - | - | B8 | - | flag | - | - | - | - | - | - | - | - | - |
| unknown deadline | - | - | - | B13 | - | - | - | - | - | - | - | - | - | - |
| unpaid-expiry timer | - | - | B9 | - | - | - | - | - | - | - | - | - | - | - |
| `SeatsExpired` | - | B4 | B9 or B12 | B12 | - | ! | - | - | - | - | - | ! | - | - |
| confirm 200 / `SeatsConfirmed` | ! | ! | ! | ! | B14 or B24 | - | ! | ! | - | - | - | - | - | ! |
| confirm `RESERVATION_LOST` | - | - | - | - | B15 | - | - | - | - | - | - | - | - | - |
| customer cancel (API) | 409 | 409 | 409 | 409 | 409 | B17 | 409 | 409 | 409 | 409 | 409 | replay | replay | 409 |
| admin cancel (API) | 409 | 409 | 409 | 409 | 409 | B18 | 409 | 409 | replay | replay | replay | 409 | 409 | 409 |
| show invalidated (cancelled / rescheduled) | D | D | B10 or B11 | B11 | D | B18 | - | - | - | - | - | B23 | B23 | - |
| release 200 / `SeatsReleased` | - | - | - | - | - | - | - | - | - | - | - | B19 | - | - |
| `RefundCreated` | ! | ! | - | - | ! | ! | B20 | B20 | B20 | - | - | m | m | B20 |
| `RefundSettled` | ! | ! | - | - | ! | ! | B22 | B22 | B22 | B22 | - | m | m | B22 |
| `RefundUnknown` / `RefundFailedEscalated` / `RefundRetried` / `RefundRejected` | ! | ! | - | - | ! | ! | m | m | m | m | - | m | m | m |

A refund event can overtake `PaymentMismatched`, so in AP and PU it is `-`; the refund obligation sweep (6.7) applies it after B16. In CM, RP and RD, a `PaymentSettled` or `PaymentMismatched` whose cell is `-` still sets `payment_settled_at` if it is null, so a late `PaymentFailed` cannot take B21.

`replay` returns the recorded decision when the idempotency key matches, else `409`. A release answer in any other state only completes the saga step. Refund events for a `TOPUP` refund always take `m`. `REFUND_PENDING` with an escalated refund stays there and is alerted. `RefundRejected` and `RefundFailedEscalated` also alert; a `COMPENSATING` or `CANCELLED` booking with a rejected refund stays as it is until the escalated refund row (5.3) is resolved.

### 5.2 Payment (SeatFlow)

States: `INITIATED`, `CAPTURE_PENDING` (sent to the provider), `UNKNOWN` (outcome uncertain), `CAPTURED` (provider reports money captured, posted confirmation not yet matched), `SETTLED`, `FAILED` (definitive). `SETTLED` is terminal. `FAILED` is terminal except for P9.

| Id | Transition | When | Events |
|---|---|---|---|
| P1 | create -> INITIATED | no row for this booking (an existing row is returned first, 6.4), no `booking_flag`, `now < pay_by` | `PaymentInitiated` |
| P2 | INITIATED -> CAPTURE_PENDING | worker; `now < pay_by`, not flagged; then call the provider | |
| P3 | CAPTURE_PENDING, UNKNOWN -> CAPTURED | provider answers `succeeded`; store `provider_payment_id` and `ledger_txn_id` | `PaymentCaptured` |
| P4 | CAPTURE_PENDING -> UNKNOWN | `processing`, timeout, 5xx, **any answer outside P3 and the closed list of 9.2** (`401`, `403`, `404`, `408`, `429`, `409 IDEMPOTENCY_CONFLICT` or `REFERENCE_ALREADY_USED`, ...; also alert), or crash found by lease expiry | `PaymentOutcomeUnknown` |
| P5 | INITIATED, CAPTURE_PENDING, UNKNOWN -> FAILED | an answer or webhook in the closed "no money moved" list of 9.2 | `PaymentFailed` |
| P6 | CAPTURE_PENDING, UNKNOWN -> SETTLED | signed webhook or status query shows the posted payment, matched | `PaymentCaptured`, `LedgerTransactionPosted`, `PaymentSettled` |
| P7 | CAPTURED -> SETTLED | same proof | `LedgerTransactionPosted`, `PaymentSettled` |
| P8 | INITIATED -> FAILED | booking closed, or `now >= pay_by` | `PaymentFailed` |
| P9 | FAILED -> SETTLED | a matched posted record arrives anyway: set `refund_on_settle`, create the 100% refund in the same transaction, alert | `LedgerTransactionPosted`, `PaymentSettled` (`refundForced: true`), `RefundCreated` |
| P10 | CAPTURE_PENDING, UNKNOWN, CAPTURED, FAILED -> CAPTURED (`escalation_reason=MISMATCH`) | the authenticated status query shows a posted record for this payment whose amount or currency differs (D15): store `posted_paise`, `posted_currency`, create the refund of exactly that amount in the same transaction, null `card_token`, `contact_name`, `contact_email` (a mismatched payment never reaches a terminal state), alert | `PaymentMismatched`, `RefundCreated` |

**Match** = the provider payment's `reference` equals `booking_id`; its id equals `provider_payment_id` (stored now if none yet); same `amountMinor`, currency `INR`; `status=succeeded`; `ledgerTransactionId` present and equal to any `ledger_txn_id` already stored.

| Trigger \ state | INITIATED | CAPTURE_PENDING | UNKNOWN | CAPTURED | SETTLED | FAILED |
|---|---|---|---|---|---|---|
| worker tick | P2 or P8 | lease expired: P4 | query; 404 and `now < pay_by`: resend; else resolve | query after 5 s grace | - | - |
| answer `succeeded` | ! | P3 | P3 | - | - | ! |
| answer `processing` | ! | P4 | - | - | - | ! |
| timeout / 5xx / any other answer | - | P4 | - | - | - | - |
| answer or webhook in the closed list (9.2) | P5 | P5 | P5 | ! | ! | - |
| webhook / query posted, matched | ! | P6 | P6 | P7 | - | P9 |
| webhook / query posted, wrong amount or currency | quarantine, alert | quarantine, verify: P10 | quarantine, verify: P10 | quarantine, verify: P10 | quarantine, alert | quarantine, verify: P10 |
| webhook / query posted, other mismatch (reference, payment id, transaction id) | quarantine, alert | quarantine, alert | quarantine, alert | quarantine, alert | quarantine, alert | quarantine, alert |
| webhook `payment.attention` (void escalated) | ! | P4 | set `escalated_at`, alert | set `escalated_at`, alert | ! | set `escalated_at`, alert |
| `BookingCompensating` | P8 | set `refund_on_settle` | set `refund_on_settle`, resolve | set `refund_on_settle` | refund (R1) | - |
| `BookingExpired` / `BookingFailed` | P8 | set `refund_on_settle` | set `refund_on_settle`, resolve | set `refund_on_settle` | - | - |
| `RefundRequested` | ! | ! | ! | ! | refund (R1) | ! |
| `RefundTopUpRequested` | ! | ! | ! | ! | top-up refund (R1), parked if no `PRIMARY` | ! |

With **no payment row**, `BookingCompensating` writes `booking_flag` and publishes `PaymentFailed(NO_PAYMENT)` so the booking cannot hang; `BookingExpired`/`BookingFailed` only write the flag. A later create for a flagged booking is `409 BOOKING_CLOSED`. The `booking_flag` writer, P1 and P2 **always** take `pg_advisory_xact_lock` on `booking_id` first (whether or not a payment row exists), then the row lock, so a late charge cannot follow compensation.

**Wrong amount or currency (D15).** Such a record is never matched: no `SETTLED`, no `PaymentSettled`, no confirmation, no ticket. The webhook goes to `webhook_quarantine` (it does **not** write `processed_event`) and the payment gets `verify_due_at`; the worker queries the provider until it answers. If the query confirms the wrong amount or currency, P10 refunds exactly what was posted (never more: Payment's cap is `posted_paise` and the Ledger caps against the charge) and Booking, on `PaymentMismatched`, releases the seats and compensates (B16). If the query shows a matching record, P6, P7 or P9 apply and the bad webhook is only alerted. A mismatched payment stays `CAPTURED`; every later payment trigger in the grid is `-` for it. Other mismatches (unknown reference, wrong payment or transaction id), and mismatches on refunds or top-ups, stay quarantined and alerted for manual action.

`SETTLED` with `refund_on_settle` creates the 100% refund in the same transaction. `LedgerTransactionPosted` is published by Payment (producer `payment-service`) as the SeatFlow record of the matched provider confirmation, so the audit trail keeps the ledger fact under its established name.

### 5.3 Refund (SeatFlow)

States: `REQUESTED`, `PENDING`, `UNKNOWN`, `SETTLED`, `FAILED_ESCALATED`.

Creation runs under the payment row lock, in this order:

1. A refund of this `(booking_id, kind)` exists: no-op. This comes before any cap check, so `refund_on_settle` followed by `BookingCompensating` raises nothing.
2. A top-up with no `PRIMARY` refund yet: store `topup_request` (the consumer succeeds). Creating the `PRIMARY` refund creates the parked top-up in the same transaction.
3. Amounts are recomputed by Payment, not trusted. Primary policy refund: `floor(amount * slabPercent / 100)` must equal the requested value. Compensation: the whole unrefunded amount (zero: nothing to do). Mismatched posting (P10, kind `PRIMARY`): exactly `posted_paise`. Top-up: `amount - primary.amount`, the fee (zero: nothing to do).
4. The amount must fit: `coalesce(posted_paise, amount) - refunded_paise - refund_reserved_paise >= requested`. Then R1.
5. If step 3 or 4 fails, the obligation is still recorded (R8): a row in `FAILED_ESCALATED` with `escalation_reason` `REJECTED_AMOUNT` or `REJECTED_CAP`, `amount_paise` = **Payment's own recomputed amount from step 3** (`fee_paise` follows from it), `requested_paise` = the value asked for (audit only, never paid), `reserved_paise` = the smaller of `amount_paise` and what fits under the cap. A later top-up is therefore computed from the correct primary amount. Test: `RefundRejectedAmountIT`.

| Id | Transition | When | Events |
|---|---|---|---|
| R1 | create -> REQUESTED | reserve cap | `RefundCreated` |
| R2 | REQUESTED -> PENDING (also UNKNOWN -> PENDING resend) | worker; then call the provider with key = `reference` | |
| R3 | UNKNOWN -> PENDING | query finds the provider refund `processing` | |
| R4 | PENDING -> UNKNOWN | timeout, 5xx, `401`, `403`, `408`, `429`, crash found by lease expiry | `RefundUnknown` |
| R5 | PENDING, UNKNOWN, FAILED_ESCALATED -> SETTLED | webhook or query shows it posted, matched (payment, reference, amount); move reserved to refunded | `LedgerTransactionPosted`, `RefundSettled` |
| R6 | REQUESTED, PENDING, UNKNOWN -> FAILED_ESCALATED | provider `failed` or `attention`, a permanent answer (`400`, `404`, `409`, `422`), or 20 attempts; cap stays reserved | `RefundFailedEscalated` |
| R7 | FAILED_ESCALATED -> PENDING | admin retry (reason, `Idempotency-Key`): pays `amount_paise` only, never `requested_paise`. First reserve the missing part, `amount_paise - reserved_paise` (zero if already fully reserved, so nothing is counted twice), under the cap, adding it to both `reserved_paise` and `payment.refund_reserved_paise` (does not fit: `409 REFUND_EXCEEDS_PAYMENT`; `amount_paise = 0`: `409 NOTHING_TO_REFUND`; state unchanged); then provider `retry`, or a create with the same reference if there is no `provider_refund_id` | `RefundRetried` |
| R8 | create -> FAILED_ESCALATED | rejected at creation (step 5), alert | `RefundRejected` |

Only requests that the provider answered count toward the 20 attempts. Timeouts, connection failures and an open breaker do not, so an outage escalates nothing by itself; a refund unsettled for over 1 h is alerted.

| Trigger \ state | REQUESTED | PENDING | UNKNOWN | SETTLED | FAILED_ESCALATED |
|---|---|---|---|---|---|
| worker tick | R2 | query after 5 s grace | query; 404: R2 | - | query every 15 min (posted: R5) |
| answer accepted (`processing` or `succeeded`) | ! | - | R3 | - | - |
| transient answer or timeout | - | R4 | - | - | - |
| webhook / query posted | ! | R5 | R5 | - | R5 |
| mismatch | quarantine | quarantine | quarantine | quarantine | quarantine |
| `failed`, `attention`, permanent answer, attempts exhausted | R6 | R6 | R6 | ! | - |
| admin retry | 409 | 409 | 409 | 409 | R7 |
| duplicate request event | - | - | - | - | - |

### 5.4 Wallet top-up (SeatFlow)

Limits are D14 (9.2); Payment may refuse early, but the provider is the enforcement.

| Trigger \ state | INITIATED | PENDING | UNKNOWN | SUCCEEDED | FAILED |
|---|---|---|---|---|---|
| worker tick | -> PENDING, call provider | lease expired: -> UNKNOWN | query; 404: resend within 10 min, else resolve | - | - |
| timeout / 5xx / `processing` / any other answer | - | -> UNKNOWN | - | - | - |
| answer `succeeded` | ! | - (await proof) | -> PENDING | - | ! |
| webhook / query posted, matched | ! | -> SUCCEEDED (`WalletToppedUp`) | -> SUCCEEDED | - | -> SUCCEEDED, alert |
| `failed`, `422 INVALID_TOKEN`, `422 TOPUP_LIMIT_EXCEEDED`, `409 REFERENCE_TOMBSTONED` | -> FAILED | -> FAILED | -> FAILED | ! | - |
| `attention` | ! | -> UNKNOWN, alert | alert | ! | ! |

### 5.5 Provider payment (ledger-service)

States: `PROCESSING` (outcome unknown or not yet captured), `CAPTURED` (card captured, not posted; never for wallet), `SUCCEEDED`, `FAILED`, `VOID_PENDING`, `VOID_ESCALATED`. The merchant sees `processing`, `succeeded`, `failed`, plus `attention=true` for `VOID_ESCALATED`.

**Fencing.** Every status change of a provider object happens under `SELECT ... FOR UPDATE` on its row and is conditional on the current status. A posting transaction locks that row **first** and posts only if the status still allows it (card: `CAPTURED`; wallet: `PROCESSING` and `now() <= captureBy`). `resolve`, starting a void and "attempts exhausted" take the same lock. No external call is made while holding it. Lock order: object row, then accounts (id order), then the original charge row. A poster exception marks the joined transaction rollback-only, so the following `FAILED` or `VOID_PENDING` update is a second transaction, again conditional.

| Trigger \ state | PROCESSING | CAPTURED | SUCCEEDED | FAILED | VOID_PENDING | VOID_ESCALATED |
|---|---|---|---|---|---|---|
| card captured | -> CAPTURED | - | - | -> VOID_PENDING, alert | - | - |
| card declined, or gateway confirms never captured (capture key tombstoned) | -> FAILED | ! | ! | - | -> FAILED | -> FAILED |
| card unknown | - | - | - | - | - | - |
| posting committed | wallet: -> SUCCEEDED | -> SUCCEEDED | - | ! | ! | ! |
| wallet: `now > captureBy` before posting (late recovery) | wallet: -> FAILED, no debit | - | - | - | - | - |
| insufficient funds or no wallet account | wallet: -> FAILED | ! | - | - | ! | ! |
| posting permanently impossible (account inactive), or attempts exhausted and no posting exists | wallet: -> FAILED | -> VOID_PENDING | - | - | - | - |
| posting reports idempotency conflict | look up by key; ours: SUCCEEDED; not ours: alert, **never void** | same | - | - | - | - |
| void (or refund of the unposted capture) confirmed | ! | ! | ! | - | -> FAILED (`LEDGER_UNRECOVERABLE`) | -> FAILED |
| void refused or unknown | ! | ! | ! | - | retry by query; 20 attempts: -> VOID_ESCALATED | - |
| `retry-void` (merchant) | 409 | 409 | 409 | 409 | 409 | -> VOID_PENDING |
| `resolve` (merchant) | wallet: -> FAILED. card: resolve the capture key at the gateway: tombstoned -> FAILED; captured -> CAPTURED; no answer -> VOID_PENDING | report | report | report | report | report |

A card payment is `FAILED` only after a confirmed void or a confirmed "never captured" (tombstoned gateway key); otherwise it is `VOID_PENDING`, which first settles the capture key and then voids. A tombstoned capture key is terminal for **every** attempt number of that capture; if an authorization was left behind on that path it is still voided, tracked like any void. `retry-void {mode: "VOID"|"REFUND"}`: if the card network definitively refuses the void, the operator chooses `REFUND`, a full card refund of the unposted capture, tracked and escalated like a void, with no ledger posting.

Webhooks: `payment.succeeded` on `SUCCEEDED`, `payment.failed` on `FAILED`, `payment.attention` on `VOID_ESCALATED`. Top-ups use the same table (card only, wallet credited), with `topup.*` webhooks.

### 5.6 Provider refund

`PROCESSING` -> `SUCCEEDED` (posted) | `FAILED` (card network definitively refused; nothing moved; cap released) | `ESCALATED` (card refunded but posting impossible, or attempts exhausted; cap stays reserved). `retry` re-opens `FAILED` (re-reserving the cap) or `ESCALATED` as `PROCESSING` under the same reference. The card step uses a new gateway attempt number only if the previous attempt was definitively refused; after a success or an unknown outcome it keeps the same key, so it cannot refund twice. Posting and status changes are fenced on the refund row as in 5.5. A repeated create replays the current object. Webhooks `refund.succeeded`, `refund.failed`, `refund.attention`.

### 5.7 Ticket

| Trigger \ state | UNUSED | REDEEMED | VOID |
|---|---|---|---|
| redeem | -> REDEEMED | same `redeem_key`: replay 200; else `409` | `409` |
| cancel or compensation (B17, B18 admin) | -> VOID | `409`, whole cancel refused | - |
| show cancelled (B18) | -> VOID | stays REDEEMED, booking still refunded (D17) | - |

## 6. Checkout saga

### 6.1 Sequence

```
Browser -> gateway-simulator: card number, publishable key -> tok_...      (card payments only)
Browser -> Booking: POST /v1/bookings                      B1, B2
Booking -> Seat: reserve                                   B3 (durable PENDING_PAYMENT before any charge)
Browser -> Booking: POST /v1/bookings/{id}/pay             B5
Booking -> Payment: create                                 P1, P2
Payment -> ledger-service: POST /v1/payments               provider: authorize, capture, post (or wallet post)
ledger-service -> Payment: signed webhook payment.succeeded   P6/P7 -> LedgerTransactionPosted, PaymentSettled
Booking: B6 -> Seat confirm -> B14 CONFIRMED + tickets -> BookingConfirmed -> Notification mails the QR
```

### 6.2 CreateBooking

`POST /v1/bookings` with `Idempotency-Key`; body `showId, showVersion, holdId, fencing, seatIds[]`. `userId`, name and email come from the JWT only; prices from the pricing port only. The full active refund policy is copied onto the booking (cached from Payment, at most 60 s old when Payment is up; when it is down the last copy is used only while less than 24 h old, D18; older or never fetched: `503`). `reserve_deadline = now + 10 min` is computed here once and sent unchanged on every retry. Same key and body replays; different body is `409`. After the replay check, a new booking is refused with `409 SHOW_CHANGED` if `show_snapshot` is cancelled, holds a newer version than the request, or the request version is below `invalidated_below_version`. One inline reserve attempt (3 s budget), then the client polls.

### 6.3 ReserveSeats

`POST /internal/v1/reservations` (service JWT). Body is exactly `bookingId, showId, holdId, userId, showVersion, fencing{generation,counter}, deadline`: Seat rejects unknown fields, so no `correlationId` in the body (use the header). `seatId` is at most 32 characters. Timeouts: connect 500 ms, read 3 s.

| Seat response | Booking action |
|---|---|
| 200 | B3, or B4 with release if the seat set differs |
| 503 `GENERATION_RECOVERING`, `REDIS_UNAVAILABLE`, `DB_UNAVAILABLE`; 409 `RESERVE_IN_PROGRESS`; timeout; 500 | retry, same `bookingId`, until `reserve_deadline` |
| 401 | refresh the service token, retry |
| 409 `SEAT_CONFLICT`, `HOLD_INVALID`, `SHOW_VERSION_MISMATCH`, `SHOW_NOT_BOOKABLE`, `RESERVATION_EXPIRED`; 404 `SHOW_NOT_FOUND` | B4; the client takes a new hold and a new key |
| 400, 403, 413, 409 `BOOKING_ID_CONFLICT` | B4 `INTERNAL_CONTRACT`, alert (400 is expected only if the deadline is already under 1 s away) |

With RFC 0001 amendment 1 a transient failure before commit keeps the hold, so the retry can succeed. If the hold could not be restored (Redis also down, or its original TTL ran out) the retry answers `HOLD_INVALID`, which is definitive. Seat's replay check by `bookingId` makes a lost response safe. Rows that Booking never learned about expire by themselves.

### 6.4 Payment start

`POST /v1/bookings/{id}/pay` with `{method: "CARD"|"WALLET", cardToken?}`. B5 stores method and token; step `START_PAYMENT` calls `POST /internal/v1/payments` (key `booking:{id}:charge`) with `bookingId, userId, amountPaise, currency, method, cardToken, payBy, contactName, contactEmail`. Payment only inserts the row and answers 202. Payment first looks up the booking's payment (under the advisory lock of 5.2) and returns the stored object **before** any `pay_by`, flag, token or state check, so a retry of an accepted create after `pay_by` replays. The closed list of answers that mean "no payment exists" is `409 BOOKING_CLOSED` and `409 PAY_BY_EXPIRED`: these are B7. Every other answer (`400`, `401`, `403`, `404`, `422`, `429`, 5xx, timeout) is retried and alerted; the booking deadlines (B8, B13) still bound it. A booking has one payment: a second `pay` returns it. No retry with another card after a decline.

### 6.5 Provider call

Payment worker sends `POST /v1/payments` (section 9.2) with `Idempotency-Key: booking:{bookingId}:charge`, `reference: bookingId`, `captureBy: payBy`, metadata `bookingId, correlationId, causationId, traceId`, and `customer {name, email}` (9.9; never inside metadata). Connect 500 ms, read 8 s. A timeout is queried by reference and resent with the same key only while `now < pay_by`; after that `resolve` turns "not found" into a tombstone, so an in-flight request cannot capture later. Never a new payment. Only the closed list of 9.2 fails a payment; any other answer leaves it `UNKNOWN` and alerts.

`SETTLED` needs the webhook, or the status query run 5 s after `CAPTURED`/`UNKNOWN` and then with back-off. The create response alone never settles.

### 6.6 Confirm

`POST /internal/v1/reservations/{bookingId}/confirm` `{"ownershipVersions": {...}}`, every seat. 200 -> B14; 409 `RESERVATION_LOST` -> B15; 503, timeout, 5xx -> retry **without compensating** (Seat may have committed); 400 -> stuck and alert. `SeatsConfirmed` is an equal trigger for B14.

### 6.7 Sweeps, leases, back-off

All sweeps claim work with `FOR UPDATE SKIP LOCKED`, lease 30 s, tick 1 s for payment and webhook work and 5 s otherwise; every state change is still guarded by `version`, so a stale lease holder is harmless. Back-off: `500 ms * 2^n`, +-25% jitter, capped at 30 s for checkout steps and 5 min for refunds, voids and webhooks. `saga_state.status=STUCK` and `saga_stuck{step}` after 5 minutes past the step deadline; it never changes the booking.

| Service | Sweeps |
|---|---|
| Booking | due saga steps; flag-lead (B8 and CS flag); unknown deadline (B13); unpaid expiry (B9); reserve deadline (B4); confirm (older than 10 s); **show invalidation**, a standing predicate (7.4), batches of 200; **missing event**: `AP`/`PU` with a payment requested over 60 s ago reads `GET /internal/v1/payments/by-booking/{id}` and applies the same trigger as the event (`CAPTURED` with `escalation_reason=MISMATCH` is `PaymentMismatched`); **refund obligation**: `CM`, `RP`, and `CP`/`CA` with an unsettled primary or top-up refund, older than 60 s, read the same endpoint, apply what it shows, and if Payment has no record of an expected refund write the request again (`BookingCompensating`, `RefundRequested` or `RefundTopUpRequested`, new `eventId`, `reissue: true`; back-off to 5 min) |
| Payment | due payments, refunds, top-ups (5.2 to 5.4); slow query of escalated refunds; verification of quarantined amount mismatches (`verify_due_at`) |
| ledger-service | unfinished provider payments, refunds, voids; webhook delivery |

### 6.8 Idempotency keys

| Hop | Key | Enforced by |
|---|---|---|
| client -> create / pay / cancel / admin cancel / redeem / top-up | client `Idempotency-Key` | unique rows, request hash, `redeem_key` |
| admin -> refund retry / void retry / policy publish | client `Idempotency-Key` | `admin_request` |
| Booking -> Seat | `bookingId` (+ ownership versions) | Seat replay and conditional updates |
| Booking -> Payment; Payment -> provider payment | `booking:{bookingId}:charge` | unique `payment.booking_id`; provider unique `(merchant, key)` and `(merchant, reference)` |
| refunds, end to end | `refund:{bookingId}`, `refund:{bookingId}:topup` | unique `(booking_id, kind)`; provider unique key and reference; cumulative cap |
| top-up | `topup:{topupId}` | provider unique key |
| provider -> gateway | `{providerObjectId}:{operation}:{attemptNo}`; `attemptNo` rises only after a confirmed definitive refusal, never after a timeout | simulator unique key |
| provider ledger postings | `pay:{id}`, `rfnd:{id}`, `tpup:{id}` | `transactions.idempotency_key` |
| webhook | event id | `processed_event` in the business transaction |
| Kafka consumers | `eventId` | `processed_event` |

Service-to-service calls inside SeatFlow use a client-credentials token of the calling service (`seatflow-booking`, `seatflow-payment`, `seatflow-notification`; role `service`, audience `seatflow-api`), so internal endpoints can restrict the caller by `azp` (11). Every outbound call has timeouts, a Resilience4j breaker and bulkhead. Shutdown stops consumers, finishes the step and releases leases.

## 7. Cancellation, refunds, show changes

### 7.1 Slabs

With `t = showStartsAt - decisionTime` (UTC): `t > 48 h` 90%; `12 h <= t <= 48 h` 75%; `4 h <= t < 12 h` 50%; `t < 4 h` or started: 0%, not cancellable (D1). `refund = floor(amountPaise * percent / 100)`, the rest is the fee. The policy is data (versioned, append-only, admin creates a new version); the booking carries a full snapshot. `RefundCalculatorTest` covers every boundary +-1 ms, tiny and maximum amounts.

### 7.2 Customer cancel

`GET .../cancellation-quote` returns percent, refund, fee, `cancellable`, reason. `POST .../cancel {expectedRefundPaise}` recomputes; a difference is `409 QUOTE_CHANGED`. B17 is one transaction: `SELECT ... FOR UPDATE` on the booking's tickets (so a concurrent scan either wins first and the cancel is refused, or loses), tickets `VOID`, `cancellation` jsonb, saga step `RELEASE_SEATS`, `RefundRequested`. B17 leaves the booking `CANCELLATION_PENDING`. The seat release follows at once: `DELETE /internal/v1/reservations/{bookingId}` **with a JSON body** `{ownershipVersions, reason: "CANCELLED"}` (the Java client must send the body).

| Release response | Action |
|---|---|
| 200, `released` or `alreadyReleased` (also after expiry or a rebooking) | step done (B19 in CP) |
| 409 `STALE_OWNERSHIP` | **never success**: Booking holds wrong versions. Saga `STUCK`, alert |
| 409 `SEAT_CONFIRMED`, 400 | bug: `STUCK`, alert |
| 503, 5xx, timeout | retry |

The refund never gates `CANCELLED` or the release (D9, "save, then free"). The release step is idempotent, is retried for as long as the booking is `CANCELLATION_PENDING`, and is alerted when that exceeds 60 s.

### 7.3 Admin cancel (D2)

`POST /admin/v1/bookings/{id}/cancel {reasonCode}`, role `admin`, `CONFIRMED` only, refused if any ticket is `REDEEMED` (checked under the ticket row locks). B18 with trigger `ADMIN_CANCEL`, 100%. The `BookingCompensating` outbox row, written in the same transaction, carries `actor {adminId, admin}` and `reasonCode`: no audit record, no cancel.

### 7.4 Compensation and show changes

`BookingCompensating` makes Payment refund 100% of whatever settled, now or later (5.2). Event order does not matter (`CompensationEventOrderingIT`, all permutations of compensating, settled, failed).

`ShowCancelled` (and, from sub-project 5, a `ShowUpserted` with a moved start time: reschedule = cancel) updates `show_snapshot` and raises `invalidated_below_version` to that event's version. A booking is **invalidated** when the show is cancelled or `booking.show_version < invalidated_below_version`. The sweep is a standing predicate, not a one-off: every tick it applies 5.1 to every invalidated booking that still has a transition, one transaction each, so a booking created in the lag window after the first pass is caught too. B5 and B14 re-check the predicate. Bookings the customer had already cancelled get the fee back (B23, D6).

### 7.5 Refunds return to the source

The provider refund mirrors the original posting: card money goes back through the card network to the card, wallet money back to the wallet. Each provider refund carries `cancelledBy`, taken from the refund trigger: `CUSTOMER` (policy cancel), `ADMIN` (D2), `VENUE` (show cancelled or rescheduled, including the top-up), or `SYSTEM` when nobody cancelled (money taken for seats that could not be given; this fourth value is **provisional**, D10 names only the first three).

## 8. Tickets

- Inserted by B14, one per seat, opaque random id. A ticket exists only for a `CONFIRMED` booking.
- QR token `v1.<ticketId>.<kid>.<signature>`, Ed25519 over `"seatflow-ticket-v1|ticketId|kid"`; computed on demand, never stored or put in an event. Owner reads `GET /v1/bookings/{id}/tickets`; Notification reads `GET /internal/v1/bookings/{id}/notification-context`.
- Key ring `TICKET_KEYS_JSON_B64` (`active` plus verification keys), generated by `make env` via `tools/devkeys`, never committed. Rotate by adding a key and switching `active`; keep old public keys until their shows end.
- `POST /v1/scanner/redeem {token, showId}` with `Idempotency-Key`, role `support`: verify signature, then `UPDATE ticket SET status='REDEEMED', redeemed_at=now(), redeemed_by=?, redeem_key=? WHERE ticket_id=? AND status='UNUSED' AND show_id=?`. One concurrent scan wins; a retry with the same key replays 200. Others: `ALREADY_REDEEMED`, `TICKET_VOID`, `WRONG_SHOW`, `UNKNOWN_TICKET`, `BAD_SIGNATURE`, `OUTSIDE_WINDOW` (start -2 h to +4 h, configurable, D16). Every attempt on a known ticket is audited (`TicketRedeemed`, `TicketRedemptionRejected` on `booking.events`); unknown or forged ones are logged and counted, best effort.

## 9. Provider specification (`services/ledger`)

All changes are in this repository's fork, as diffs on the Ledger import commit (`26ac55f` today). The rewrite of 9.8 step 5 gives that commit a new id and a pruned, parameterised tree; the untouched baseline then exists only in the local bundle made by that step.

### 9.0 Verified starting point

From code and the survey (nothing executed): Java 21, Spring Boot 3.3.4; `POST /transactions` is idempotent by key (hash over refs, amount, currency, type); no metadata, lookup by key, partial refund or merchant authentication; a request with no `Authorization` header is trusted as internal; `TransactionPoster` locks both accounts and calls holds-service for every non-clearing debit; `external-clearing-*` and `fx-clearing-*` may go negative; Flyway V1-V11 exist; currencies seeded are USD, EUR, GBP; `ledger-service` listens on 8090 by default (`SERVER_PORT`); gateway-simulator does deposits and withdrawals only, with no authentication.

**Baseline gate first (D11):** `mvn -B verify` and the chaos scenarios 01-09 (`make chaos-test` runs 01-05; 06-09 by hand) once on the untouched fork, results recorded, failures fixed or waived. The old scripts may then be removed. New, smaller **provider failure tests** for the kept payment path replace them and must pass before SeatFlow integrates (T11a): database lost during posting; ledger-service killed between capture and posting, and during a refund or void; gateway-simulator unavailable or timing out per operation; webhook receiver down and back; two ledger-service replicas running recovery and delivery. Each ends with a balanced ledger, no double posting or double card operation, no payment both posted and `failed`, and every webhook delivered or `DEAD`.

### 9.1 Merchant authentication

- Secret key `sk_test_<keyId>_<random 256 bit>` in `Authorization: Bearer`; publishable key `pk_test_...` valid only for tokenization.
- Table `merchant_api_key(key_id, merchant_id, secret_sha256, status, created_at)`; constant-time compare. The dev merchant `seatflow` is bootstrapped at start from env: `LEDGER_MERCHANT_SECRET_KEYS` (one or two keys), `LEDGER_WEBHOOK_SECRETS` (one or two), `LEDGER_WEBHOOK_URL`; generated by `make env`, never committed or logged. Bootstrap inserts new key ids, revokes ids no longer listed, and **refuses to start** if a known id has a different secret (a new secret needs a new id).
- API keys are stored only as hashes. HMAC needs the webhook secret itself, so it is **not** stored in the database: ledger-service and Payment (`PROVIDER_WEBHOOK_SECRETS`) read it from the environment. Webhook rotation: add the new secret to Payment, then to the provider (which signs with both), then drop the old one on both sides. API key rotation: add at the provider, switch Payment, remove the old one.
- A servlet filter guards `/v1/**`: bad or missing key `401`. Every object is scoped to its merchant; another merchant's id is `404`.
- `ledger.api.legacy.enabled` (default true) is **false** in SeatFlow: `/transactions`, `/accounts`, `/wallets`, `/transfers`, `/reconciliation` answer `404` (the admin view has its own API, 9.9), so the "no header means internal" rule and the spoofable `X-Internal-Caller` header are unreachable.

### 9.2 Payments API

Mutating calls require `Idempotency-Key`; same key and body replays (`200`, `X-Idempotent-Replay: true`), different body `409 IDEMPOTENCY_CONFLICT`. The hash covers reference, amount, currency, method type and `customerRef` (wallet method, top-up path); not the token, metadata, `customer` or `cancelledBy`. **The key is looked up and the stored object returned before any deadline, token, limit or state check**, so a resend of an applied create never answers `422`. Create and `resolve` take the same `pg_advisory_xact_lock` on `(merchant, reference)` around lookup, tombstone check and insert.

**Closed list of "no money moved" answers** for a payment: an object with `status=failed`, `422 CAPTURE_DEADLINE_PASSED`, `422 INVALID_TOKEN`, `409 REFERENCE_TOMBSTONED` (also what `resolve` reports for a reference it tombstones). A caller treats every other answer as unknown.

| Call | Notes |
|---|---|
| `POST /v1/payments` | `{reference, amountMinor, currency:"INR", method:{type:"CARD", cardToken} or {type:"WALLET", customerRef}, captureBy, metadata, customer?:{name, email}}` -> `201 {paymentId, reference, status, amountMinor, currency, method, ledgerTransactionId?, failureCode?, amountRefundedMinor, attention}`. A decline or insufficient funds is a `201` with `status=failed`. `409 REFERENCE_ALREADY_USED` (one payment per reference, enforced by a unique index and mapped to 409, never 500), `409 REFERENCE_TOMBSTONED`, `422 CAPTURE_DEADLINE_PASSED`, `422 INVALID_TOKEN`. |
| `GET /v1/payments/{paymentId}`, `GET /v1/payments/by-reference/{reference}` | status; `404` if none |
| `POST /v1/payments/by-reference/{reference}/resolve` | returns the payment, forcing a pre-capture one to `failed`; if none exists, tombstones the reference |
| `POST /v1/payments/{paymentId}/retry-void` | `{mode: "VOID" or "REFUND"}`; 5.5 |
| `POST /v1/payments/{paymentId}/refunds` | `{reference, amountMinor, metadata, cancelledBy}`; partial refunds; `422 REFUND_EXCEEDS_PAYMENT {remainingMinor}`, `422 PAYMENT_NOT_SUCCEEDED` |
| `GET /v1/refunds/{id}`, `GET /v1/refunds/by-reference/{reference}`, `POST /v1/refunds/{id}/retry` | |
| `GET /v1/wallets/{customerRef}` | `{balanceMinor, currency}`; zero if never topped up |
| `POST /v1/wallets/{customerRef}/topups` | `{reference, amountMinor, currency, cardToken, customer?:{name, email}}`; `422 TOPUP_LIMIT_EXCEEDED` (limits below) |
| `GET /v1/topups/by-reference/{reference}`, `POST /v1/topups/by-reference/{reference}/resolve` | |
| `GET /v1/reports/transactions?after=`, `GET /v1/reports/integrity` | merchant's postings, and the last ledger reconciliation run; used by SeatFlow reconciliation instead of database access |
| `POST /v1/webhook-events/{id}/redeliver` | |

**Wallet limits (D14), configurable:** a top-up is ₹100 to ₹10,000 and may not take the balance above ₹20,000. Create takes an advisory lock on `(merchant, customerRef)`, checks `balance + pending top-ups + amount <= max` (pending: every non-terminal top-up) and inserts the row before any card call; the top-up posting takes the same lock first, so the sum cannot be read half-moved. The limit applies to top-ups only and never blocks a refund to wallet.

**Reuse of posting logic.** The provider service commits the object row (`PROCESSING`) before calling the card network, then in one transaction locks that row, checks its status (5.5), calls the existing `TransactionPoster.postInTransaction` (joins the outer transaction), updates the object and inserts the webhook row. Lost-race exceptions are handled outside the transaction, as `TransactionService` does today. The controller-level clearing-account header rule does not apply to this in-process path. The poster skips the shape checks of `TransactionService.validate` (positive amount, distinct accounts, required fields), so the provider service runs them itself. A wallet payment with no wallet account answers insufficient funds, not the poster's account-not-found.

### 9.3 Accounts and money movements

Seeded: `external-clearing-INR` (outside world; clearing prefix, may go negative) and `merchant-seatflow-revenue-INR` (funds-checked). Wallets `wallet-<merchant>-<sha256(customerRef)>-INR` are created on first top-up, funds-checked.

| Movement | Debit | Credit | Type |
|---|---|---|---|
| card payment | external-clearing | revenue | `CHARGE` |
| wallet top-up | external-clearing | wallet | `TOPUP` |
| wallet payment | wallet | revenue | `CHARGE` |
| card refund (after the card network refund) | revenue | external-clearing | `REFUND` |
| wallet refund | revenue | wallet | `REFUND` |
| void of an unposted capture | none | none | |

### 9.4 Atomic cumulative refund cap

1. On refund create, one conditional update on the provider payment row: `refund_reserved + refunded + amt <= amount`.
2. At posting, inside `TransactionPoster` (new `PostingOptions.refundOf`): lock both accounts (existing id order), then `SELECT ... FOR UPDATE` the original `CHARGE` row, check type, `POSTED`, `refunded_minor + amt <= charged_minor`, post, and `UPDATE ... SET refunded_minor` conditionally.
3. A `CHECK (refunded_minor <= charged_minor)` constraint is the last line.

The existing reversal path takes the same original-row `FOR UPDATE` after the account locks and re-checks `refunded_minor = 0` **inside** the poster (same lock order, no deadlock). Tests: `RefundCapConcurrencyIT`, `RefundMirrorsSourceIT`, `ReversalVsRefundIT`.

### 9.5 Migrations

| Version | Content |
|---|---|
| V12 | `transactions`: `reference`, `metadata jsonb` (`bookingId`, `correlationId`, ...), `charged_minor`, `refund_of_transaction_id`, `refunded_minor` + checks; INR accounts |
| V13 | `merchant`, `merchant_api_key`, `provider_payment` and `provider_topup` (with `customer_name`, `customer_email`), `provider_refund` (with `cancelled_by`), `reference_tombstone`, `pii_unmask_log` |
| V14 | `webhook_event(id, merchant_id, type, body, status, attempts, next_attempt_at, delivered_at)` with a partial index on undelivered rows |

`SchemaMigrationIntegrationTest` lists table names exactly; each migration adds its names there. New database roles get default privileges for later tables. Init scripts run only on a fresh volume: after pulling these changes run `make reset`.

Other flags (all default to the upstream behaviour, so existing tests run unchanged; the SeatFlow Compose file sets them): `holds.enabled=false` (the poster skips the held-balance call; the balance check stays; holds-service is removed, D10). `fx-service` is removed (D10): `fx.enabled=false` removes the cross-currency endpoints and `fx.transfer-sweep.enabled=false` stops `FxTransferRecoverySweep`. No processor is deployed, so the Ledger `outbox` would grow for ever: `ledger.outbox.enabled=false` makes the poster skip the insert **and**, by the same property, reconciliation skips the `OUTBOX_MISSING` check and the stale-row scan with its processor-backed stuck check (otherwise every posting would become a finding and K9 could never be met). Tested by a reconciliation run with the outbox off over postings older than the grace window: `COMPLETED`, no findings.

**Scaling (items 5 and 8).** The single-instance Debezium processor is not deployed: webhooks are delivered by a `SKIP LOCKED` poller that runs in any number of ledger-service replicas. Every posting locks the revenue account; start with one account and measure (`loadtest/ledger-payments.js`). Only if the measurement fails, shard revenue and clearing by hash of `reference` (a refund mirrors its original, so no other state changes). A hot show holds about 500 confirmable bookings, so no sharding is seeded now.

### 9.6 Card tokenization and gateway-simulator

Two HTTP connectors. **Public** (published to the host): only `POST /v1/card-tokens` and its preflight; everything else `404`. **Internal** (provider network only, header `X-Sim-Service-Key`): the rest. Legacy deposit and withdrawal endpoints and the RabbitMQ listener are disabled in SeatFlow.

Tokenization: `Authorization: Bearer pk_test_...`; CORS explicit origin list (`SIM_CORS_ALLOWED_ORIGINS`, no wildcard, no credentials); per-IP token bucket (default 30/min, burst 10, `429`), body limit 2 KB. Luhn and expiry checked. The number and CVC are **never stored or logged**: no request-body logging, no validation error echoes values. Stored: token, merchant, last4, brand, scenario, expiry (15 min). Tokens are **single use**: the first authorize consumes one, and a replay of that operation by key still returns its result. CORS is not a security control against non-browser callers; the rate limit and test-only keys are.

| Internal call | Behaviour |
|---|---|
| `POST /v1/charges` | authorize `{token, amountMinor, currency, captureBy}` -> `AUTHORIZED` or `DECLINED` |
| `POST /v1/charges/{id}/capture` | `AUTHORIZED` -> `CAPTURED`; refused after `captureBy` |
| `POST /v1/charges/{id}/void` | `AUTHORIZED` or unrefunded `CAPTURED` -> `VOIDED` |
| `POST /v1/charges/{id}/refunds` | partial; sum never exceeds the charge |
| `GET /v1/operations/by-key/{key}`, `POST .../resolve` | outcome of any keyed operation, or tombstone the key |

All are idempotent by key (`{objectId}:{operation}:{attemptNo}`, 6.8), and the key is looked up before token, deadline or state checks. The sum of successful refunds never exceeds the charge, across all keys and attempt numbers. Tombstoning a capture key blocks capture of that charge under every attempt number; an authorization left `AUTHORIZED` by it is voided by the provider. INR is added to `SupportedCurrencies`. Failure scenarios, chosen by test card, by `X-Sim-Scenario` (only when enabled) or by global config per operation (authorize, capture, void, refund): `SUCCESS`, `DECLINE`, `INSUFFICIENT_FUNDS`, `TIMEOUT_APPLIED`, `TIMEOUT_NOT_APPLIED`, `ERROR_500_APPLIED`, `ERROR_500_NOT_APPLIED`, `SLOW:<ms>`, `UNKNOWN_THEN_SUCCESS`. Test numbers are documented in the simulator README. Tests: `NoPanInLogsTest`, `TokenizeCorsAndRateLimitIT`, `PublicConnectorExposesOnlyTokenizeIT`, `ChargeIdempotencyIT`, `ResolveTombstoneRaceIT`, `FailureScenarioMatrixIT`.

### 9.7 Webhooks

- Destination is fixed on the merchant record (never taken from a request): `POST http://payment:8080/v1/provider/webhooks`, not routed by the API Gateway.
- Body: `{id, type, createdAt, data: {objectId, paymentId?, reference, status, attention, amountMinor, currency, method, ledgerTransactionId?, failureCode?, metadata}}`.
- Header `X-Ledger-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + rawBody)>`; two `v1` values during secret rotation.
- Receiver: at most 16 KB; verify over the raw bytes, constant time, **before** parsing; reject `|now - t| > 5 min` (`401`, counted, alerted). `t` and signature are fresh on every attempt. Dedupe by event id in `processed_event` in the same transaction as the change. Answer `2xx` only after commit.
- An authentic notification with an unknown reference or mismatched amount, currency or transaction id: store in `webhook_quarantine` without writing `processed_event`, alert, answer `200` (automatic retrying cannot help; a manual redeliver after a fix is processed normally). A wrong amount or currency on a known payment also schedules the verifying status query (D15, 5.2).
- Delivery: at least once, any order; connect 1 s, read 5 s; back-off 1 s doubling to 5 min for 24 h, then `DEAD` with alert and manual redeliver.
- Loss of every webhook is covered by the status query (6.5). **Invariant 2:** a booking reaches `CONFIRMED` only through `PaymentSettled`, which Payment publishes only after matching a verified webhook, or the same posted record from the authenticated status query.

### 9.8 Cleanup before the folder is pushed

`26ac55f` is not on `origin` yet and contains upstream demo credentials (compose passwords, a Keycloak realm with client secrets and user passwords, logins in the README, secrets in `scripts/` and `chaos/lib`, a replication role password) and an end-of-life Spring Boot. After the baseline gate:

1. Keep `ledger-service`, `gateway-simulator` and the admin part of `web` (9.9). Delete the customer web pages, `fx-service` and `holds-service` (D10), the old `chaos` scripts (D11), `transaction-processor`, `api-gateway` and monitoring (owner informed, D11), and then what only served those: `scripts`, the upstream Keycloak realm, Toxiproxy, the replication-role init script, and the upstream plans and specs in `services/ledger/docs`. Adjust the parent POM, Compose, Dockerfiles, Makefile and web routes, and switch the removed callees off by property (9.5). RabbitMQ stays until the simulator no longer needs it (9.6).
2. Remove credential defaults (`${DB_PASSWORD}` with no fallback) and demo logins in docs; values come from `.env`.
3. Move both modules to Spring Boot 4.1 (D13, 15), time-boxed; if the box is exceeded, a dated written scan exception.
4. Pass a Trivy secret and vulnerability scan on `services/ledger`.
5. **Before the first push of `main`** (D12): rewrite the unpushed commits so the literals are in no commit, then update the `26ac55f` references. The exact literals are listed only in an ignored local file, never in a tracked document or script; ordinary-word defaults are found by assignment patterns, and throwaway Testcontainers passwords in test code are allowed. Nothing on `origin` changes; no force-push. This is done separately, not as part of a document change.

### 9.9 Admin view and customer data (D10)

- **Screens:** the upstream admin pages for transactions, accounts and reconciliation, adapted. Customer pages, holds and payment-rail screens are removed. The view is read-only for money: no reversal, transfer or other posting from it. Payments and refunds show the customer's name and email and, on refunds, `cancelledBy`.
- **Login (provisional):** the provider's own, in ledger-service: one admin user from env (`LEDGER_ADMIN_USER`, `LEDGER_ADMIN_PASSWORD_BCRYPT`), session cookie `HttpOnly`, `SameSite=Strict`, 15 min idle timeout, CSRF token, login rate limit. No second Keycloak and no link to SeatFlow's. The login grants the admin role.
- **API:** `/admin-api/**` on ledger-service, reached through the web container's proxy; `127.0.0.1` only.
- **Masking:** name and email are masked by the server in every response. `POST /admin-api/payments/{id}/unmask {reason}` (same for top-ups) needs the admin role; it writes `pii_unmask_log(admin, object, reason, at)` in the same transaction before returning the values, and returns nothing if that write fails. The application role has INSERT and SELECT only on that table.
- **Containment:** name and email are stored only in the provider's payment and top-up rows (and SeatFlow's tables of 4.1). They never appear in logs, errors, events, webhooks, transaction metadata or descriptions, merchant API responses or reports. No card data anywhere here.
- **Tests:** `NoCustomerPiiInLogsTest` (ledger-service, Booking, Payment), `NoPiiInWebhooksOrReportsIT`, `AdminViewAuthIT`, `AdminUnmaskAuditIT`.

## 10. Events

Envelope as in project-rules.md section 5, unchanged; `aggregateSeq` gapless per `(producer, aggregateId)`; `actor.role` stays within `customer, admin, support, system`. Topics and keys are unchanged; **no new topic** except dead-letter topics.

The four existing `booking.*` payload schemas are closed and Seat validates them: open them (`additionalProperties: true`, add optional fields; allowed by `libs/events/compat`) while forbidding card fields by name (`"cardNumber": false`, `"pan": false`, `"cvv": false`, `"cvc": false`), so the existing `*.extra-field.json` fixtures stay invalid. Deploy Seat before Booking publishes the richer payloads.

| Topic (key, producer) | Types and payload essentials |
|---|---|
| `booking.events` (bookingId, booking-service) | `BookingCreated`, `BookingAwaitingPayment`, `PaymentRequested`, `PaymentUnknown`, `PaymentResolved`, `BookingConfirmed`, `TicketsIssued` (ids, never tokens), `BookingFailed`, `BookingExpired`, `BookingCompensating` (reason, amount, reasonCode), `CancellationDecided` (slab, refund, fee, trigger, policyId), `RefundRequested`, `RefundTopUpRequested`, `BookingCancelled`, `BookingRefunded`, `TicketRedeemed`, `TicketRedemptionRejected` |
| `payment.events` (paymentId or topupId, payment-service) | `PaymentInitiated`, `PaymentCaptured`, `PaymentOutcomeUnknown`, `LedgerTransactionPosted` (ledgerTransactionId, reference, transactionType, amount, currency, via), `PaymentSettled`, `PaymentMismatched` (expected and posted amount and currency, ledgerTransactionId), `PaymentFailed`, `RefundCreated`, `RefundUnknown`, `RefundSettled`, `RefundFailedEscalated`, `RefundRetried`, `RefundRejected`, `RefundPolicyPublished`, `WalletToppedUp`, `WalletTopUpFailed` |
| `admin.actions` (target id, booking-service or payment-service) | `AdminActionDenied`, `AdminActionFailed` (action, target, result code, reason code): written through the outbox in their own transaction for authenticated admin-endpoint requests that were refused or failed. Requests with no valid token are logged and counted only (best effort) |

| Consumer group | Consumes |
|---|---|
| `booking-service-payment` | payment and refund results |
| `booking-service-seat` | `SeatsConfirmed`, `SeatsExpired`, `SeatsReleased` |
| `booking-service-catalog` | `ShowUpserted`, `ShowCancelled` |
| `payment-service-booking` | `RefundRequested`, `RefundTopUpRequested`, `BookingCompensating`, `BookingExpired`, `BookingFailed` |
| `notification-service` | confirmed, failed, expired, compensating, cancelled, refunded, `RefundSettled` |

At-least-once with inbox. **Transient errors (database, broker, lock, timeout) are retried without limit** with back-off capped at 30 s: the offset is not committed and the stall is alerted. Only an invalid message (envelope, schema, unknown version) or a `!` cell goes to `<group>.dlq` with the original `eventId`, after 3 attempts for `!`. Kafka order is never assumed. `PaymentSettled` carries `refundForced`; `RefundRejected` carries the `refundId` of its row. Notification commits a `notification` row in the inbox transaction and sends from a worker, so mail failures never stall or dead-letter a consumer. Each payload gets a JSON Schema in `libs/events/schema/payloads`, registered in Go and Java.

## 11. SeatFlow API

Errors `{code, message, ...}`. Services validate JWTs and ownership themselves; someone else's resource is `404`. A correlation filter accepts or creates `X-Correlation-Id` (the API Gateway is not built yet).

| Service and path | Role |
|---|---|
| Booking `POST /v1/bookings`, `GET /v1/bookings[/{id}]`, `POST .../pay`, `GET .../cancellation-quote`, `POST .../cancel`, `GET .../tickets` | customer (owner) |
| Booking `POST /v1/scanner/redeem` | support |
| Booking `POST /admin/v1/bookings/{id}/cancel` | admin |
| Booking `GET /internal/v1/bookings/{id}/notification-context` | service, `azp=seatflow-notification` |
| Payment `GET /v1/wallet`, `POST /v1/wallet/topups`, `GET /v1/wallet/topups/{id}` (`customerRef` from the JWT only) | customer |
| Payment `POST /internal/v1/payments`, `GET /internal/v1/payments/by-booking/{id}` (payment with `escalation_reason`, `posted_paise`, `posted_currency`, and its refunds), `GET /internal/v1/refund-policies/active` | service, `azp=seatflow-booking` |
| Payment `POST /admin/v1/refund-policies`, `POST /admin/v1/refunds/{id}/retry`, `POST /admin/v1/payments/{id}/retry-void {mode, reasonCode}` | admin, `Idempotency-Key` |
| Payment `POST /v1/provider/webhooks` | HMAC signature (no JWT) |

Every mutating admin endpoint takes an `Idempotency-Key`; success is audited by its business event, refusal or failure on `admin.actions` (10). Admin read and search endpoints belong to sub-project 7. The provider's own admin API is separate (9.9).

## 12. Failure matrix

All tests pending. `e2e` = `tests/e2e-checkout` against the real stack.

### 12.1 Crash points

| # | Crash or loss | Recovery | Test |
|---|---|---|---|
| X1 | after B1, before reserve | saga sweep reserves | `CheckoutCrashIT.afterCreate` |
| X2 | Seat committed, answer lost | replay by `bookingId` | `CheckoutCrashIT.seatCommittedNoReply` (e2e) |
| X3 | after B5, before Payment create | `START_PAYMENT` retries with stored token | `PaymentStartIT.crashBeforeCall` |
| X4 | Payment row, worker not started | lease claim | `PaymentWorkerIT.crashAfterInitiated` |
| X5 | request sent to provider, Payment died | lease expiry: P4, query by reference | `PaymentWorkerIT.crashDuringProviderCall` |
| X6 | provider row committed, card call lost | provider sweep queries by key | `ProviderRecoveryIT.crashDuringAuthorize` |
| X7 | card captured, posting not done | provider sweep posts | `ProviderRecoveryIT.crashAfterCapture` |
| X8 | posted, webhook not delivered | dispatcher resumes; Payment queries after 5 s | `WebhookDispatcherIT.crashBeforeSend`, `StatusQueryIT.settlesWithoutWebhook` |
| X9 | webhook received, crash before commit | no `2xx`, redelivered once | `WebhookReceiverIT.crashBeforeCommit` |
| X10 | `SETTLED` committed, relay not run | outbox relay | `OutboxRelayIT.crashBeforePublish` |
| X11 | after B6, before confirm | confirm sweep | `ConfirmCrashIT.beforeCall` |
| X12 | Seat confirmed, before B14 | replay `alreadyConfirmed` or `SeatsConfirmed` | `ConfirmCrashIT.afterSeatCommit` (e2e) |
| X13 | after B14, before mail | relay; unique `(booking, kind)` | `NotificationIT.duplicateSendsOneMail` |
| X14 | after B17, before release | saga sweep; refund proceeds | `CancelCrashIT.beforeRelease` |
| X15 | released, before B19 | replay `alreadyReleased` | `CancelCrashIT.afterRelease` (e2e) |
| X16 | after a `RELEASE_SEATS` decision in B4, B7, B9 to B13, B16, B24 | saga sweep releases; else Seat expiry | `ReleaseCrashIT.eachDecision` |
| X17 | refund sent, Payment died | query by reference, same key | `RefundCrashIT.duringProviderCall` |
| X18 | card refunded, refund posting not done | provider sweep posts | `ProviderRefundIT.crashBeforePosting` |
| X19 | void requested, provider died | sweep queries the void | `ProviderVoidIT.crashDuringVoid` |

### 12.2 Dependencies and timing

| # | Condition | Behaviour | Test |
|---|---|---|---|
| F1 | Seat transient 503 or `RESERVE_IN_PROGRESS` | retry same id | `ReserveTransientIT.eachCode` |
| F2 | Seat DB fails before commit, Redis up | hold kept, retry succeeds | `reserve_test.go` `TestTransientFailureKeepsHold`; `FreshReserveAfterDbBlipIT` (e2e) |
| F3 | as F2 but the hold cannot be restored | `HOLD_INVALID`, B4 | `ReserveDefinitiveIT.holdLostAfterDbError` |
| F4 | definitive Seat rejection | B4 | `ReserveDefinitiveIT.eachCode` |
| F5 | Payment create answers `BOOKING_CLOSED` or `PAY_BY_EXPIRED`; any other error | B7, release; others retry and alert | `PaymentStartIT.definitiveRejection`, `.otherErrorsRetry` |
| F6 | compensation before any payment row | `NO_PAYMENT` answer; late create refused | `BookingFlagIT.noLateCharge` |
| F7 | card declined / wallet insufficient | `FAILED`, B7 | `PaymentScenarioIT.decline`, `.insufficientWallet` (e2e) |
| F8 | card timeout, applied | `processing`, then `succeeded` | `PaymentScenarioIT.timeoutApplied` (e2e) |
| F9 | card timeout, not applied | tombstone after `captureBy`, `FAILED` | `PaymentScenarioIT.timeoutNotApplied` (e2e) |
| F10 | provider unreachable | `UNKNOWN`; resend before `payBy`, then resolve when back | `PaymentProviderDownIT` |
| F11 | provider posting permanently fails after capture | tracked void | `ProviderVoidIT.voidsAndFails` |
| F12 | void keeps failing | `VOID_ESCALATED`, `attention`, alert, admin retry-void | `ProviderVoidIT.escalates`, `PaymentAttentionIT` |
| F13 | posting idempotency conflict | query by key, no void | `ProviderPostingIT.conflictNeverVoids` |
| F14 | seat sweeper versus payment in flight | flag at `reservedUntil - 45 s` keeps rows | `FlagLeadIT.sweeperDoesNotExpireInFlight` (e2e) |
| F15 | flag not delivered in time (Booking or Kafka down) | seats expire; later settle -> 100% refund | `FlagLeadIT.lateFlagRefunds` |
| F16 | unknown past `unknownDeadline` | B13, late capture refunded | `UnknownDeadlineIT` |
| F17 | settle after expiry | B16, refund | `LateSettlementIT` |
| F18 | `RESERVATION_LOST` | B15, refund | `ConfirmLostIT` (e2e) |
| F19 | Seat down at confirm | wait, alert, no compensation | `ConfirmTransientIT` |
| F20 | `STALE_OWNERSHIP` on release | stuck and alert | `ReleaseStaleIT.neverSucceeds` |
| F21 | refund fails or stays unknown | escalated; seats already free | `RefundEscalationIT` |
| F22 | Kafka down | outbox accumulates; sweeps and queries progress; flag cannot reach Seat (F15) | `KafkaOutageIT` (e2e) |
| F23 | Booking or Payment Postgres down | 503, offsets not committed (retried without limit), webhook not acked | `DbOutageIT` per service |
| F24 | Redis down | Seat 503, F1; confirm and release still work | `RedisDownCheckoutIT` (e2e) |
| F25 | Keycloak down | cached token; steps retry | `ServiceTokenIT` |
| F26 | SMTP down | send worker retries, alert; consumer and booking unaffected | `NotificationIT.smtpDown` |
| F27 | pricing or policy source down at create | `503`, nothing written; cached policy used only while under 24 h old | `CreateBookingIT.dependencyDown`, `.stalePolicy` |
| F28 | crash mid-saga, two workers | lease and version guard | `SagaLeaseIT` |
| F29 | provider create applied, response lost, resend after `captureBy` or token expiry | stored object replayed, no `422` | `ProviderReplayBeforeValidationIT` |
| F30 | retry of an accepted Booking to Payment create after `pay_by` | stored payment replayed, no B7 | `PaymentStartIT.replayAfterPayBy` |
| F31 | provider answers `401`, `403`, `404`, `408`, `429` or a `409` outside the closed list | `UNKNOWN`, alert, never `FAILED` | `PaymentWorkerIT.nonDefinitiveAnswers` |
| F32 | posted record for a `FAILED` payment | P9, B16, 100% refund | `LatePostingAfterFailedIT` |
| F33 | `resolve` or attempt exhaustion races posting | one wins under the row lock; never posted and `failed` | `ProviderResolveVsPostingIT` |
| F34 | wallet payment recovered after `captureBy` | `FAILED`, no debit | `ProviderRecoveryIT.walletAfterCaptureBy` |
| F35 | create races `resolve` tombstone | either a payment or a tombstone | `ProviderCreateVsResolveIT` |
| F36 | refund or void retried after a definitive refusal | new attempt number; can succeed, never twice | `ProviderRetryAfterRefusalIT` |
| F37 | void permanently refused | operator refunds the capture, `FAILED` | `ProviderVoidIT.refundInsteadOfVoid` |
| F38 | refund request rejected by Payment | escalated row, alert, admin retry | `RefundRejectedIT` |
| F39 | refund request event never processed (dead-lettered or lost) | refund obligation sweep re-issues it | `RefundObligationSweepIT` |
| F40 | top-up request before the primary refund | parked, created with the primary | `TopUpRefundIT.parkedBeforePrimary` |
| F41 | seat release keeps failing after B17 | stays `CANCELLATION_PENDING`, retried, alerted; refund proceeds | `CancelReleaseIT.alertsWhilePending` |
| F42 | internal endpoint called by the wrong service | `403` | `InternalCallerAllowListIT` |
| F43 | admin request refused or failed; duplicate admin request | `admin.actions` event; idempotent replay | `AdminAuditIT`, `AdminIdempotencyIT` |
| F44 | posted amount or currency wrong, above or below the expected | never confirmed; verified, exactly the posted amount refunded, seats released, alert | `MismatchedPostingIT.refundsExactlyPosted`, `.neverConfirms` |
| F45 | webhook shows a wrong amount, status query shows the right one, or is unreachable | right record settles; unreachable: query retried, no refund yet | `MismatchedPostingIT.queryDecides` |
| F46 | concurrent top-ups near the balance limit; refund to a full wallet | limit holds; refund succeeds | `TopUpLimitConcurrencyIT`, `RefundAboveWalletLimitIT` |

### 12.3 Messages, webhooks, races

| # | Case | Behaviour | Test |
|---|---|---|---|
| W1 | bad signature or stale `t` | `401`, nothing written | `WebhookSignatureTest` |
| W2 | duplicate webhook | inbox no-op | `WebhookReceiverIT.duplicate` |
| W3 | webhook before the create response | P6 | `WebhookReceiverIT.beforeResponse` |
| W4 | webhook after a query settled it | no-op | `WebhookReceiverIT.afterQuery` |
| W5 | authentic but mismatched | quarantine without inbox row, alert; amount or currency: F44; other: manual, redelivery after a fix applies | `WebhookReceiverIT.mismatch`, `.redeliverAfterFix` |
| W6 | receiver down for hours | retries, `DEAD`, redeliver | `WebhookDispatcherIT.deadAndRedeliver` |
| W7 | two dispatcher replicas | `SKIP LOCKED` | `WebhookDispatcherIT.twoReplicas` |
| M1 | duplicate Kafka event | inbox no-op | `InboxIT` per consumer |
| M2 | `SeatsExpired` and `PaymentSettled` in either order | refund | `EventOrderingIT.expiryVsSettle` |
| M3 | refund events before `PaymentSettled` | B20/B22 from dead states | `EventOrderingIT.refundFirst` |
| M4 | poison message | DLQ, original id; a transient error never dead-letters | `ConsumerDlqIT` |
| M5 | concurrent cancel clicks; cancel versus show cancel | one decision | `CancelRaceIT` |
| M6 | cancel versus ticket scan | exactly one wins | `CancelVsScanIT` |
| M7 | concurrent scans, and scan retry | one winner; same key replays | `TicketRedemptionRaceIT` |
| M8 | concurrent refunds | cap holds in both systems | `RefundCapConcurrencyIT` |
| S1 | show cancel with bookings in all 14 states | per 5.1 | `ShowCancelSagaIT.everyState` |
| S2 | booking created in the Seat lag window | compensated | `ShowCancelSagaIT.lagWindow` (e2e) |
| S3 | show cancel after customer cancel, also while the first refund is stuck | one top-up, total <= payment | `TopUpRefundIT` |
| S4 | large show, duplicate events | batched, resumable | `ShowCancelSagaIT.batched` |
| S5 | admin cancel with a scanned ticket; show cancel with scanned tickets | admin cancel refused; show cancel refunds 100% (D17) | `AdminCancelIT`, `ShowCancelSagaIT.scannedRefunded` |
| S6 | reschedule applied after an earlier sweep pass, or while confirming | B5 refused; B24 or B18; no ticket for the old time | `ShowCancelSagaIT.lateBooking`, `.rescheduleAtConfirm` |

## 13. Reconciliation invariants

`tools/reconcile` reads SeatFlow schemas with read-only roles and the provider **only through its report API**. Seat rows and ledger postings win any disagreement. Each check gets a test with deliberately inconsistent data.

| # | Invariant |
|---|---|
| K1 | `CONFIRMED` booking implies confirmed seat rows, a `SETTLED` payment and a ledger `CHARGE` of the same amount and reference |
| K2 | a confirmed seat implies booking `CONFIRMED`, or `CONFIRMING_SEATS` within its deadline |
| K3 | every ledger `CHARGE` belongs to a booking that is `CONFIRMED`, cancelled, or has a refund tracked (any state) to cover it |
| K4 | per payment, refunds <= the amount posted (the booking amount, or `posted_paise` for a mismatch) in Payment and in the ledger, and the settled totals agree |
| K5 | at most one `CHARGE` per booking; at most one `PRIMARY` and one `TOPUP` refund |
| K6 | `COMPENSATING`/`REFUNDED` bookings with money taken have refund rows totalling 100% of it; `CANCELLATION_PENDING`/`CANCELLED` bookings with a refund due have the matching `PRIMARY` row (and `TOPUP` after B23). Escalated and rejected rows count as tracked and are reported by K10 |
| K7 | tickets are usable only for `CONFIRMED` bookings; `REDEEMED` has `redeemed_at` |
| K8 | no active saga or provider object beyond its deadline; no `PENDING_PAYMENT` row beyond `reservedUntil + hard cap` |
| K9 | the provider integrity report shows zero imbalances; wallet balances are never negative |
| K10 | `webhook_quarantine` has no unhandled row, no `DEAD` webhook, no `topup_request` older than 1 h; every escalation listed, including mismatched payments and rejected refunds of cancelled bookings |

## 14. Deployment

### 14.1 Isolation and ports

Compose profile `ledger`: `ledger-postgres` (its own container, databases `ledger_db` and `gateway_sim_db`), `ledger-service`, `gateway-simulator`, `ledger-web` (admin view, on `provider` only). Networks: SeatFlow services stay on the default network; the provider has `provider`; `provider-edge` joins only `ledger-service` and `payment` (API calls one way, webhooks the other). Provider containers cannot reach SeatFlow's Postgres, Kafka or Redis (`tools/checks/ledger.sh` asserts it). `make up-ledger` = `core` + `ledger`; `core` alone serves up to payment, which then stays pending and expires.

| Listener | Host port |
|---|---|
| Seat / Waiting Room (existing) | 8090 / 8091 |
| Booking / Payment (debug, 127.0.0.1) | 8092 / 8093 |
| ledger-service | none by default; container port set to 8080 with `SERVER_PORT`, so its 8090 default never clashes with Seat |
| gateway-simulator public tokenize connector (127.0.0.1) | 8095 |
| gateway-simulator internal connector | none |
| `ledger-web`, the provider admin view (127.0.0.1) | 8096 |

### 14.2 Memory and connections

Budgets (`mem_limit`), not measurements; verify with `docker stats`.

| Group | Containers (MB) | Total |
|---|---|---|
| existing core | postgres 768 (from 512), redis 320, kafka 1024, keycloak 1024, seat 256, waiting-room 128 | 3.5 GB |
| sub-project 3 | booking 640, payment 640, notification 384, mailhog 64 | 1.7 GB |
| ledger | ledger-postgres 384, ledger-service 512, gateway-simulator 384, ledger-web 64 | 1.35 GB |
| later | gateway about 384, catalog 512, audit 128 | 1.0 GB |
| `obs` | Prometheus, Grafana, Loki, Tempo, collector | about 2 GB |
| all | | about 9.5 GB |

Do not combine `obs` with a load test. SeatFlow Postgres has `max_connections=200`: Seat 60 per replica, Keycloak capped at 20, Booking 20, Payment 20, Notification 5, Catalog 10, Audit 10 = 145 with one Seat replica. A second Seat replica needs smaller pools or a higher limit. The provider's pools are on its own Postgres.

New `make env` values: merchant secret and publishable keys, webhook secret, provider admin password hash, per-service Keycloak client secrets, simulator service key, provider database passwords, ticket key ring. Booking/Payment/Notification database passwords already exist.

## 15. Build plan

**Java line.** Spring Boot 3.x is out of open-source support (3.5 ended 2026-06-30). New services and the two kept Ledger modules use **4.1.x** (open-source support to 2027-07-31, checked on endoflife.date 2026-12-07), Java 21. A root `pom.xml` aggregates `libs/events/java`, `libs/platform/java`, `services/{booking,payment,notification}`, `tests/e2e-checkout`; `services/ledger` keeps its own POM.

Each task ends with its tests and `make lint test` green.

| # | Task | Needs | Done when |
|---|---|---|---|
| T0 | Ledger baseline gate (chaos 01-09, once) | - | results recorded |
| T1 | Prune and scrub the fork, holds, FX and outbox off by property (9.8 steps 1, 2; 9.5); history rewrite before the first push (step 5, D12) | T0 | remaining tests green, secret scan clean |
| T2 | Ledger modules to Boot 4.1 (D13, time-boxed) | T1 | existing tests green, or a dated written scan exception |
| T3 | Seat: keep hold on transient reserve failure (RFC 0001 amendment 1) | - | `TestTransientFailureKeepsHold` and Lua tests |
| T4 | Contracts: payload schemas, fixtures, DLQ topics | - | `make schema-compat`, Seat consumer tests with extra fields |
| T5 | `libs/platform/java` (outbox, inbox, authn with the `azp` allow-list and the HMAC webhook exemption, service token, correlation filter, logging, leases), root POM, Java CI jobs (build, Testcontainers, dependency-check) | T4 | library ITs in CI |
| T6 | Simulator: tokenize, connectors, charges, capture, void, refunds, failure modes | T2 | tests in 9.6 |
| T7 | Ledger: V12, V13, merchant auth, legacy API off, holds off, wallet payments, status and resolve | T2 | auth, wallet and replay ITs |
| T8 | Ledger: card payments, provider recovery and void | T6, T7 | `ProviderRecoveryIT`, `ProviderVoidIT` |
| T9 | Ledger: refunds and cap; top-ups with limits (D14) and balance; reports | T8 | `RefundCapConcurrencyIT`, `TopUpLimitConcurrencyIT`, refund and top-up ITs |
| T10 | Ledger: webhooks (V14) | T7 | `WebhookDispatcherIT` |
| T11 | Compose `ledger` profile, networks, Dockerfiles, image scans, `tools/checks/ledger.sh`, `make env` secrets, `make up-ledger` | T9, T10 | smoke green, memory recorded |
| T11a | **Gate (D11):** provider failure tests for the kept payment path (9.0), `make -C services/ledger failure-test` | T11 | all pass; no SeatFlow service integrates before this |
| T11b | Ledger admin view (9.9): login, `/admin-api`, adapted admin screens, masking, unmask log | T9, T11 | tests of 9.9 |
| T12 | Ledger load test, hot-account decision | T11 | results file |
| T13 | Payment: schema, machine, create, `booking_flag`, provider client, Dockerfile | T5, T7, T11a | `BookingFlagIT`, `PaymentWorkerIT` (provider stub from fixtures) |
| T14 | Payment: webhook receiver, status query, republish | T13 | W1 to W5, X8, X9 |
| T15 | Payment: refunds, policy store, top-up refund, escalation | T14 | refund ITs |
| T16 | Payment: wallet endpoints | T14 | top-up grid tests |
| T17 | Booking: schema, machine, create, pricing port, reserve, Dockerfile, `tools/checks/booking.sh` | T3, T5 | X1, X2, F1 to F4 |
| T18 | Booking: tickets, signing keys, redemption | T17 | `TicketSigningTest`, M7 |
| T19 | Booking: payment, flag, confirm, sweeps, consumers | T15, T18 | X3, X11, X12, F5, F14 to F19 |
| T20 | Booking: customer and admin cancel, compensation | T19 | `RefundCalculatorTest`, X14 to X16, M5, M6, S5 |
| T21 | Booking: show cancel and top-up trigger | T20 | S1 to S4 |
| T22 | Notification, MailHog, `tools/checks/payment.sh` | T19 | X13, F26 |
| T23 | E2E module, stub-versus-real parity on shared fixtures, reconcile K1 to K10, provider failure tests re-run, RFC 0003 rows | all above | `make test-e2e`, zero discrepancies |

The realm gains one client per calling service (6.8); that change, and any other to the realm or init scripts, says `make reset` in its commit. Confirm in T17 that customer tokens carry `email` and `name`.

**Testing approach.** Per module: Testcontainers Postgres and Kafka, stubs for neighbours loaded from shared JSON fixtures (`tests/contracts/{seat,provider}/`). The same fixtures are replayed against the real Seat and provider in `tests/e2e-checkout` (D8). Concurrency tests use real Postgres.

## 16. Deviations and risks

(C1, the one-transaction cancel, is closed: D9; project-rules.md section 4 and spec section 5 now say the same.)

| # | Written | Reality | Handling |
|---|---|---|---|
| C2 | invariant 12: services re-validate JWTs | the provider authenticates the merchant by API key; the webhook receiver by HMAC | inherent in the provider model (P); user ownership is still enforced by SeatFlow services |
| C3 | invariant 6: client idempotency key on every mutating endpoint | tokenization creates a disposable token with none; webhooks use the event id | accepted: no money moves on either by itself |
| C4 | invariants 10, 11: unmasking is audited, audit is hash-chained | the provider shares no queue with SeatFlow, so its unmask records are not in SeatFlow's audit chain | append-only `pii_unmask_log` in the provider (9.9) |

Risks: the Boot 4 move of the Ledger (Jackson 3, test changes) is the largest unknown, hence T2 early; `libs/events/java` uses Jackson 2 and must be checked under Boot 4; the revenue account serializes postings (T12); a webhook path outage adds at least 5 s to checkout; a Booking outage near `reservedUntil` turns paid checkouts into refunds (F15).

## 17. Questions raised by this RFC (all answered)

No question is open.

| # | Question | Answer |
|---|---|---|
| Q1 | Two-transaction cancel? | Yes, "save, then free" (D9). |
| Q2 | Which unused Ledger parts are deleted? | Customer web pages, `fx-service`, `holds-service`; an admin view stays (D10). Old `chaos` scripts after the baseline run, and `transaction-processor`, `api-gateway`, monitoring (D11; owner informed). `scripts` and the upstream realm follow because they only serve removed parts (9.8). |
| Q3 | Keep demo passwords off GitHub? | Yes: `.env` and a rewrite of the unpushed commits before the first push (D12). |
| Q4 | Boot 4.1 for the kept Ledger modules? | Yes, after pruning, before payment features, time-boxed (D13). |
| Q5 | Build the FX saga escalation? | Dropped: `fx-service` is removed (D10, D14). |
| Q6 | Wallet limits? | D14 (9.2). |
| N1 | Chaos coverage after the changes? | Old scripts once on the baseline, then new failure tests as a gate (D11). |
| N2 | Posted payment with the wrong amount or currency? | Verify, refund exactly what was taken, release, alert (D15). |
| N3 | Scan window? | Start -2 h to +4 h, configurable (D16). |
| N4 | Show cancellation with scanned tickets? | 100% to every booking (D17). |
| N5 | Age of a cached refund policy? | Under 24 h (D18). |
