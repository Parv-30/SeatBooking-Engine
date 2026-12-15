# Checkout load tests after three fixes, 2026-12-15

Card checkout runs (`checkout.js`) at 500, 1,000 and 2,000 VUs plus the 1,000-VU burst, on one laptop, code at commit `dd07a27` (HEAD of `feat/mail-design`). It contains the three fixes made after the earlier run in [2026-12-15-final-load-tests.md](2026-12-15-final-load-tests.md):

- `f0785d9` Payment's charge worker runs the claimed rows in parallel (8 threads, provider bulkhead 16).
- `e07a656` Booking's saga sweep runs steps in parallel (8 threads, batch 16), is woken after a settlement, and Booking's Payment bulkhead is 24.
- `dd07a27` Seat finishes the `ReserveSeats` handoff when the caller hangs up.

Each run was done once, on freshly emptied volumes, so run-to-run variance is unknown (the earlier file records two 1,000-VU hold runs at 168 ms and 80 ms p99 that differed only in what else was running).

**Headline**

- **No double booking, nothing lost.** `make reconcile` and `make reconcile MONEY=1` (K1-K10) reported 0 discrepancies after every run. A new reverse check (every Postgres `seat_booking` row has a Redis seat key) found 0 missing and 0 extra in every run.
- **Confirmation is much faster.** Pay to `CONFIRMED` median: 500 VUs 1.6 s (was 5.4 s on the earlier 2026-12-15 run, 28.2 s on 2026-12-13); 1,000 VUs 8.7 s (was 24.9 s); burst 18.7 s (was 38.5 s). The Booking "settled to `CONFIRMED`" step is now 0.03-0.31 s median (was 3.1 / 16.1 / 27.3 s).
- **The burst conflict did not recur.** 1,000 VUs, 5 s ramp, one seat each: 500 holds for 500 seats (was 505), 0 `FAILED_SEATS_UNAVAILABLE` (was 5), 0 `double booking prevented`, 0 `commit failed, outcome unknown`, 500 `CONFIRMED`. The conditions that cause it were present (4 reserve calls took longer than 3 s on a host at 100 % CPU), so this is supporting evidence for the fix, from one run; the cause of the original five is still inferred (see seat-conflict-report).
- **Targets missed, stated as misses:** hold p99 < 150 ms is met at 500 VUs (18.6 ms) and 1,000 VUs (64 ms, was 227 ms), and is **missed in the burst (1.07 s, was 572 ms) and at 2,000 VUs (1.2 s)**. The burst hold p99 is worse than on the earlier run. The host's CPU was at 100 % in both (k6 and the whole stack share the laptop).
- **Next bottleneck:** Payment to Ledger: payment row to captured is 13.8 s median in the burst and 15.2 s at 2,000 VUs (0.7 s at 500). Provider calls average 0.20-0.42 s and rise with load, and Payment's worker has 8 threads, which bounds it at about 20-40 charges/s; Ledger and the simulator were not at a core limit, so which of the two limits is not proven. Under the burst Booking's request path is also slow (create p50 2.2 s) with a 20-connection pool that accumulated 1,251 s of acquire wait. Details below. Nothing was tuned.

## Machine and method

- Same machine as the earlier run: Windows 11 laptop, Intel i5-13500HX (14 cores, 20 threads), 15.7 GB RAM. Docker 29.10.1 (WSL2) with 20 CPUs and 7.6 GiB. Free host RAM before each run: 1.8-2.0 GB (lowest sample 0.5 GB during the 2,000-VU run, no OOM); Chrome, Norton and other desktop software were running (not closed).
- k6 v2.4.0 on the same host, outside Compose. Compose project `sf-load` (`core` and `ledger` profiles, `docker-compose.e2e.yml` plus `docker-compose.loadtest.yml`), images built from HEAD (`dd07a27`, working tree clean apart from an unrelated `README.md` edit), one replica of every service, memory limits as in those files. Own env file from `make env`, own host ports (README "Checkout run"); `make mail-guard` passed on every fresh stack. The owner's `seatflow` project was not started, rebuilt or touched; its 17 stopped containers were unchanged at the end.
- Each size started from empty volumes (`down -v`, `make up-ledger`, mint 2,000 users, add the load-test override with `--build --wait`, seed the 500-seat show 6c0a7f10-...-0500). Run with `VUS=n RAMP_S=30 checkout.js` (burst: `VUS=1000 RAMP_S=5 MAX_SEATS=1`), then 20 s wait for the stack to drain, then the checks below. Every booking was final (`CONFIRMED`) and every payment `SETTLED` before reconciling.
- Measured with: k6 summaries (hold, create, reserved and confirm trends are k6's; `confirm_latency` is coarse by up to the 500 ms poll); stage times from the Booking and Payment tables (`booking.payment_requested_at`, `payment.created_at`, `captured_at`, `booking.payment_settled_at`, `updated_at`, exact); `docker stats --no-stream` every ~4 s (peak of the samples, CPU 100 % = one core, short peaks can be missed); host CPU, free RAM and k6 working set every ~7 s; Seat `/metrics`, Booking and Payment `/actuator/prometheus` scraped before and after each run (deltas; the stack was fresh, so the "before" values were near zero); Seat, Booking and Payment container logs from the start of each run, counted with grep (`double booking prevented`, `commit failed, outcome unknown`, `PAYMENT_BULKHEAD_FULL`, ERROR/WARN lines). The log counts use fixed strings from the earlier report. **Raw files and all Seat, Booking and Payment logs of every run are kept in `.tmp/loadtest-2026-12-15b/` (gitignored)** as `<run>.seat.log`, `.booking.log`, `.payment.log`, `.k6.log`, `.summary.json`, `.stats`, `.post.txt`, `reconcile-*.txt`, `reverse-*.txt`.
- Only checkout was run (as asked). The hot-show hold-only runs of the earlier file were not repeated.

## Results by run

`—` = not measured. Earlier columns are copied from the two earlier files (2026-12-13 at commit `24cd2d5`: single-threaded charge worker; 2026-12-15 at `f0785d9`: parallel charge worker only).

| | 12-13, 500 | 12-15, 500 | **now, 500** | 12-15, 1,000 | **now, 1,000** | 12-15, burst | **now, burst** | **now, 2,000** |
|---|---|---|---|---|---|---|---|---|
| Ramp / seats per VU | 30 s / 1-2 | 30 s / 1-2 | 30 s / 1-2 | 30 s / 1-2 | 30 s / 1-2 | 5 s / 1 | 5 s / 1 | 30 s / 1-2 |
| Wall time | 68 s | 41.5 s | **39.3 s** | 41.7 s | **39.4 s** | 66 s | **40.0 s** | 47.6 s |
| `CONFIRMED` | 376 | 380 | 389 | 391 | 387 | 500 | 500 | 391 |
| Holds granted (k6 `hold_success`) vs 500 seats | — | — | 389 holds, 494 seats | — | 387, 500 seats | 505 | **500** | 391, 500 seats |
| `FAILED_SEATS_UNAVAILABLE` | 0 | 0 | 0 | 0 | 0 | **5** | **0** | 0 |
| VUs with no free seat after 20 tries | 124 | 120 | 111 | 609 | 613 | 495 | 500 | 1,609 |
| Unfinished / other failed bookings | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| 5xx (k6 `server_errors_5xx`) | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| Failed HTTP responses | — | — | 3,045 = all 409 holds | — | 13,000 = all 409 | — | 10,261 = all 409 | 32,762 = all 409 |
| Hold p50 / p95 / **p99** | 17 / 103 / **170 ms** | 11 / 17 / **21.7 ms** | 9.9 / 14.8 / **18.6 ms** | 68 / 188 / **227 ms** | 12 / 39 / **64 ms** | 326 / 498 / **572 ms** | 560 / 960 / **1,070 ms** (miss) | 621 / 1,140 / **1,200 ms** (miss) |
| Create booking p50 / p99 | - / 420 ms | 42 / 795 ms | 33 / 141 ms | 150 / 631 ms | 128 / 608 ms | 1.78 / 5.08 s | 2.19 / 5.79 s | 673 ms / 1.85 s |
| Create to `AWAITING_PAYMENT` (k6 `reserved_latency`) p50 / p99 | - / 452 ms | 55 / 823 ms | 44 / 389 ms | 189 / 653 ms | 158 / 654 ms | 12.2 / 36.6 s | 10.6 / 18.8 s | 0.93 / 3.0 s |
| **Pay to `CONFIRMED` (k6) p50** / p95 / p99 | **28.2** / 39.8 / 40.4 s | **5.4** / 8.4 / 9.3 s | **1.58** / 2.63 / 2.73 s | **24.9** / 28.9 / 29.9 s | **8.71** / 10.6 / 11.1 s | **38.5** / 52.8 / 54.2 s | **18.7** / 20.3 / 20.6 s | **19.1** / 24.6 / 25.0 s |
| HTTP requests/s | 363 | 233 | 170 | 719 | 535 | 790 | 656 | 882 |
| `PAYMENT_BULKHEAD_FULL` retries (Booking to Payment, all retried) | 1 | 21 | **0** | 21 | **11** | 33 | **0** | 28 |

The 500 and 1,000 runs are directly comparable with the earlier ones (same script, ramp, seed). Request rate is mostly rejected holds and polls, so it falls when bookings finish sooner; it is not a throughput measure. In the 500-VU run Redis and Postgres each have 494 seat rows because 389 buyers took 1-2 seats (the old runs' 498 and 500 are the same effect).

### Stage latency from the databases (seconds, `CONFIRMED` bookings; p50 / p95 / max)

| Stage | 500 | 1,000 | burst | 2,000 |
|---|---|---|---|---|
| Pay accepted to Payment row created | 0.01 / 0.03 / 0.12 | 0.05 / 0.16 / 2.36 | 0.18 / 0.84 / 2.38 | 0.22 / 1.20 / 3.33 |
| Payment row to captured (Payment worker, Ledger, simulator) | 0.70 / 1.32 / 2.15 | 4.33 / 5.06 / 5.38 | **13.80 / 15.50 / 16.28** | **15.22 / 21.10 / 22.13** |
| Captured to Booking sees the settled payment (Ledger webhook, Payment, Kafka) | 0.67 / 1.17 / 1.74 | 3.71 / 5.80 / 6.14 | 2.41 / 5.87 / 6.22 | 1.42 / 2.41 / 3.52 |
| Settled to `CONFIRMED` (Booking confirm step, Seat, tickets) | **0.03 / 0.07 / 0.11** | **0.11 / 0.36 / 0.57** | 0.07 / 6.82 / 9.87 | 0.31 / 1.32 / 2.06 |
| Pay accepted to `CONFIRMED` | 1.48 / 2.28 / 2.76 | 8.43 / 10.23 / 11.38 | 17.46 / 19.70 / 20.09 | 17.93 / 23.23 / 23.93 |

Earlier run, same queries: settled to `CONFIRMED` was 3.13 / 16.1 / 27.3 s median at 500 / 1,000 / burst; pay request to Payment row created p95 was 32.4 s in the burst (now 0.84 s). The two Booking saga steps (start payment, confirm) no longer wait on the 5 s sweep. The remaining wait is in Payment and the Ledger.

Payments captured per second (`payment.captured_at`): 500 VUs 389 in 33 s (peak second 38); 1,000 VUs 387 in 21 s (peak 30); burst 500 in 24.7 s, about 20/s on average, peak 75 in one second; 2,000 VUs 391 in 27 s, about 14.5/s, peak 34.

### Server-side counters (deltas over each run)

| | 500 | 1,000 | burst | 2,000 |
|---|---|---|---|---|
| Seat hold handler: requests | 3,434 | 13,387 | 10,761 | 33,153 |
| Seat hold handler: mean (`seat_hold_duration_seconds`) | 1.3 ms | 2.8 ms | 30.0 ms | 23.8 ms |
| Seat hold handler: answered within 150 ms | 100 % | 100 % | 96.6 % | 95.7 % |
| `seat_reserve_requests_total` reserved / conflict / rejected / unavailable | 389 / 0 / 0 / 0 | 387 / 0 / 0 / 0 | **504** / 0 / 0 / 0 | 391 / 0 / 0 / 0 |
| `seat_double_booking_prevented_total` (and log lines) | 0 (0) | 0 (0) | 0 (0) | 0 (0) |
| `commit failed, outcome unknown` log lines | 0 | 0 | 0 | 0 |
| `redis repaired from postgres` log lines | 0 | 0 | 0 | 0 |
| `seat_hold_events_lost_total` | 0 | 0 | 0 | 0 |
| Seat ERROR/WARN lines; Payment ERROR/WARN lines | 0; 0 | 0; 0 | 0; 0 | 0; 0 |
| Booking ERROR lines (all `payment_create_retry` / `PAYMENT_BULKHEAD_FULL`) | 0 | 11 | 0 | 28 |
| Booking Hikari (pool 20): acquires, total acquire wait, timeouts | 16,333; 0.08 s; 0 | 25,147; 0.61 s; 0 | 42,876; **1,251 s**; 0 | 27,149; **162 s**; 0 |
| Payment Hikari (pool 20): acquires, total acquire wait, timeouts | 4,318; 0.27 s; 0 | 4,660; 1.31 s; 0 | 5,679; 0.49 s; 0 | 4,251; 2.72 s; 0 |
| Payment provider calls: count, mean, max | — | 442, 0.20 s, 1.5 s | 601, 0.27 s, 5.2 s | 391, 0.42 s, 3.8 s |

In the burst, 504 `POST /internal/v1/reservations` reached Seat for 500 bookings, and exactly 4 of them took longer than 3 s inside Seat (38 took longer than 1 s; max 3.7 s). Booking's read timeout is 3 s, so I read the 4 extra calls as 4 Booking retries after a hang-up, each of which Seat finished and answered 200 (every reserve answered 200; no conflict, no `HOLD_INVALID`, no failed booking). That is an inference from counts (Seat's access log does not name the caller). It is the situation the Seat fix targets: on the earlier run the same situation ended in 5 conflicts.

Payment's provider-call numbers are the resilience4j "successful" call timer (create, status and other provider calls together; the stack was fresh, so deltas are about the whole value). `payment_worker_in_flight` and `saga_steps_in_flight` were 0 after every run.

### CPU and memory (peak of `docker stats` samples; CPU 100 % = one core)

| Container | 500 | 1,000 | burst | 2,000 |
|---|---|---|---|---|
| booking | 336 MiB / 181 % | 367 / 430 % | 436 / **566 %** | 401 / **685 %** |
| payment | 318 / 206 % | 318 / 191 % | 318 / 245 % | 306 / 255 % |
| ledger-service | 365 / 150 % | 345 / 255 % | 351 / 130 % | 347 / 217 % |
| ledger-postgres | 99 / 45 % | 98 / 64 % | 99 / 41 % | 85 / 82 % |
| gateway-simulator | 296 / 72 % | 300 / 150 % | 309 / 62 % | 304 / 147 % |
| postgres | 251 / 105 % | 280 / 162 % | 306 / 242 % | 297 / 226 % |
| kafka | 405 / 104 % | 434 / 294 % | 388 / 265 % | 386 / 128 % |
| seat | 37 / 43 % | 58 / 99 % | 71 / 151 % | 96 / 204 % |
| notification | 291 / 98 % | 280 / 109 % | 284 / 142 % | 284 / 122 % |
| redis | 8 / 9 % | 9 / 24 % | 9 / 35 % | 10 / 39 % |
| keycloak | 604 / 5 % | 594 / 8 % | 592 / 1 % | 582 / 3 % |

Host: CPU peaked at 67 % (500 VUs), then 100 % (1,000, burst, 2,000 VUs) on all 20 threads; k6 working set peak 0.31, 0.56, 0.64 and 1.20 GB; lowest free RAM 1.2 GB, 0.67 GB, 0.71 GB and 0.50 GB.

## Reconcile after each run

All commands run after every booking was final and the 20 s drain. `make reconcile` (six Postgres invariants plus Redis-against-Postgres; example, 500 VUs):

```
reconcile: postgres invariants (loadtest/invariants.sql)
  ok   dup_show_seat                0
  ok   rowcount_vs_distinct         0
  ok   ownership_history            0
  ok   confirmed_finite_deadline    0
  ok   history_without_outbox       0
  ok   ownership_version_unique     0
reconcile: redis vs postgres (all shows; postgres wins, nothing is repaired)
  seat_booking rows: 494 (CONFIRMED=494); redis seat keys: 494
  ok   REDIS_NAMES_OTHER_BOOKING    0
  ok   REDIS_MISSING_OWNER          0
  ok   REDIS_ORPHAN_MARKER          0
  ok   REDIS_ORPHAN_RESERVED        0
RECONCILE OK: 0 discrepancies
```

| Run | `make reconcile` | `make reconcile MONEY=1` (K1-K10 all 0) | Reverse check |
|---|---|---|---|
| 500 | 0 discrepancies (494 seat rows, 494 Redis keys) | 0 discrepancies (389 bookings, 494 seat rows, 389 payments, 0 refunds, 494 tickets, 389 ledger postings) | 494 rows, 494 Redis keys, 0 rows without a key, 0 keys without a row |
| 1,000 | 0 discrepancies (500, 500) | 0 discrepancies (387 bookings, 500 seat rows, 387 payments, 500 tickets, 387 postings) | 500 / 500, 0, 0 |
| burst | 0 discrepancies (500, 500) | 0 discrepancies (500 bookings, 500 seat rows, 500 payments, 500 tickets, 500 postings) | 500 / 500, 0, 0 |
| 2,000 | 0 discrepancies (500, 500) | 0 discrepancies (391 bookings, 500 seat rows, 391 payments, 500 tickets, 391 postings) | 500 / 500, 0, 0 |

### Reverse direction (Postgres to Redis)

`make reconcile` only walks Redis keys and asks Postgres about each; a Postgres seat row with no Redis key is not reported (the gap the seat-conflict report describes). I added a check without changing the reconcile tool: a read-only `psql` query `SELECT show_id, seat_id, status, booking_id, reserved_until < now() FROM seat.seat_booking` on the stack's Postgres, the Redis keys from `redis-cli --scan --pattern 'hold:{*}:*'` (the same key pattern the tool reads), and `comm` of the two sorted lists of `(show, seat)` pairs. Script and outputs: `.tmp/loadtest-2026-12-15b/reverse.sh`, `reverse-<run>.txt`, `<run>.pg-seats`, `<run>.redis-seats`. Result after every run: every `seat_booking` row has a Redis key (0 without), and no Redis seat key lacks a row (0). Limits: it runs after the load has drained, so it cannot see the transient window (an outcome-B gap of 20-30 s while a reserve is in flight); it shows that nothing stayed out of step afterwards. All rows were `CONFIRMED`, so the "accounted for" case (expired `PENDING_PAYMENT` rows without keys) did not arise. Adding it to `tools/reconcile` as a fifth check is small, but I did not change the tool (asked not to unless trivial; it needs a `LoadPostgresSeats` against the existing `pgSeat` list and a set difference, plus a test).

## Bottlenecks, with evidence (nothing was tuned)

1. **Payment row to captured (Payment worker, Ledger, simulator): the largest stage in the burst and at 2,000 VUs (13.8 s and 15.2 s median; 0.7 s at 500).** Provider calls from Payment averaged 0.20 s at 1,000 VUs, 0.27 s in the burst and 0.42 s at 2,000 VUs, so the call time grows with load. Payment's worker runs 8 threads (`PAYMENT_WORKER_THREADS` default; provider bulkhead 16), which at 0.27-0.42 s a call is about 19-30 charges/s; the measured capture rate was about 20/s in the burst and 14.5/s at 2,000 VUs, with 500 and 391 arrivals bunched into 5-30 s. Payment's Hikari pool had no wait (total 0.5-2.7 s), Payment CPU peaked at 245-255 %. Ledger-service (130-255 %), ledger-postgres (41-82 %) and the simulator (62-150 %) were all well below a core limit on a 20-thread host, but the host itself was at 100 %. So the limit is Payment's thread count times a provider latency that rises with host load; I cannot say which of the two is the cause without a run with more worker threads or the Ledger on spare CPU, and I did not vary `PAYMENT_WORKER_THREADS`. No `ERROR` or `WARN` from Payment, Ledger or the simulator in any run.
2. **Booking's request path under the burst.** Create p50 2.19 s and create to `AWAITING_PAYMENT` p50 10.6 s in the burst (Seat's reserve and confirm calls together had p50 77 ms, p95 0.81 s in Seat's access log). Booking peaked at 566 % CPU (685 % at 2,000 VUs) and its 20-connection Hikari pool accumulated 1,251 s of acquire wait in the burst (mean 29 ms over 42,876 acquires, concentrated while 1,000 VUs arrive in 5 s) and 162 s at 2,000 VUs; at 1,000 VUs it was 0.6 s, at 500 VUs 0.08 s. The pool-wait numbers come from the Hikari `acquire_seconds_sum` counter; the `acquire_seconds_max` gauge is a decaying window and read 1 ms for the burst, so use only the sum. This is consistent with the pool (or the Tomcat and CPU contention behind it) limiting the burst; not isolated. The saga sweep is no longer the limit (settled to `CONFIRMED` p50 0.03-0.31 s). One tail remains: settled to `CONFIRMED` p95 6.8 s in the burst.
3. **Hold latency above 1,000 VUs (burst, 2,000 VUs) is the shared host.** Seat's handler averaged 24-30 ms and answered 95.7-96.6 % of holds within 150 ms (1.3-2.8 ms and 100 % in the calm runs), Seat CPU 151-204 %, Booking 566-685 %, Kafka 128-265 %, host 100 %. k6 sees 0.6 s median. As in the earlier file, this setup cannot separate Seat from the load generator and the rest of the stack. A burst of 1,000 buyers that all create and pay at once is also what loads Booking and Payment most, which probably explains why the burst hold p99 (1.07 s) is worse than on the earlier run (0.57 s) even though Seat's code did not get slower; I have no run that shows this directly.
4. **Ledger webhook dispatcher (about 20 rows per 1 s tick).** Captured to settled was 0.67 / 3.71 / 2.41 / 1.42 s median (p95 up to 5.9 s). It stays within seconds even with 500 captures in 25 s, so it is not the limit now. It was not isolated (no dispatcher metric).
5. **`PAYMENT_BULKHEAD_FULL`:** 0 / 11 / 0 / 28 retries (earlier 21 / 21 / 33) with Booking's bulkhead at 24; the 1,000-VU and 2,000-VU runs still hit it, every one retried and nothing lost. Counts vary run to run (0 in the burst), so this is not a clear improvement.

Not a bug found. Nothing here points at a code defect.

## Not run, and limits

- Not run: hold-only runs (`hot-show.js`), 3,000-10,000 VUs, a burst at 2,000 VUs, any repeat of a run to measure variance, `waiting-room.js`, replica scaling, chaos tests. The Seat fix is supported by one burst run and the earlier throwaway reproduction in the seat-conflict report, not by a repeated test.
- Single runs on a laptop that also runs k6 and desktop software; differences of tens of percent between runs (for example hold p99 at 1,000 VUs, or the burst) can be noise. The 500 and 1,000 VU confirmation improvements (3.4x and 2.9x at the median) and the burst (2x) are far larger than that.
- No code or configuration was changed between runs or tuned (worker threads, batch sizes, pools, bulkheads all at the defaults of HEAD; Compose does not wire `BOOKING_SAGA_*` or `PAYMENT_WORKER_*`). Mail went to MailHog only (real mail off, `make mail-guard` passed).
- The 20 s wait before the checks means rows still inside their deadline were not yet released; all were `CONFIRMED`.
