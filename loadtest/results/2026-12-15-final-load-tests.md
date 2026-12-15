# Final load tests, 2026-12-15

Hot-show hold runs (`hot-show.js`, 500 to 10,000 VUs) and card checkout runs (`checkout.js`, 500 and 1,000 VUs) on one laptop, code at commit `f0785d9` (Payment's parallel charge worker). Every number below comes from the runs listed here; each run was done once, so run-to-run variance is unknown (two 1,000-VU hold runs that differ only in which containers were running gave p99 168 ms and 80 ms).

**Headline**

- **No double booking in any run.** `make reconcile` reported 0 discrepancies after every run, and `make reconcile MONEY=1` (K1-K10) after every checkout run.
- **The hold p99 < 150 ms target is met up to 500 VUs (13 ms) and, in one of two runs, at 1,000 VUs (80 ms vs 168 ms). It is missed at 3,000, 5,000 and 10,000 VUs (1.8 s, 3.1 s, 9.7 s).** Above 1,000 VUs the extra latency is not in Seat's handler (see "Where the time goes"); the load generator shares the laptop with the stack.
- **10,000 VUs ran to the end** (k6 used 4.0 GB) but is not clean: p99 9.7 s, 5 answers with a status other than 201/409/429/503. Highest step with zero 5xx/503/429 and an unexpected-status count of 0: 5,000 VUs (but its p99 is 3.1 s). Highest step that also meets p99 < 150 ms: 500 VUs in every run, 1,000 VUs in one of two.
- **Checkout confirmation is much faster than on 2026-12-13** at 500 VUs (pay to `CONFIRMED` median 5.4 s against 28.2 s; hold p99 22 ms against 170 ms), but it is still slow under a burst (38 s median at 1,000 VUs arriving in 5 s). Payment's parallel worker is no longer the limit; Booking's saga sweep is (evidence below).
- **5 customers lost a seat they had held, with Postgres preventing the double booking each time** (burst run). Cause not established; see "Findings".

## Machine and method

- Windows 11 laptop, Intel i5-13500HX (14 cores, 20 threads), 15.7 GB RAM. Docker 29.10.1 (WSL2) with 20 CPUs and 7.6 GiB. 2-3.5 GB of host RAM was free during runs; Chrome, Norton and other desktop software were running (I did not close them).
- k6 v2.4.0 on the same host, outside Compose. Compose project `sf-load` (`core` and `ledger` profiles, `docker-compose.e2e.yml` plus `docker-compose.loadtest.yml`), images built from HEAD (`f0785d9`), one replica of every service, memory limits as in those files (Seat 1 GiB, Waiting Room 512 MiB, MailHog 256 MiB). Own env file and host ports (README "Checkout run"); `make mail-guard` passed. The owner's `seatflow` project was not touched.
- Measured with: k6 end-of-test summaries (`--summary-export`, stdout); `docker stats --no-stream` every ~4 s (peak of the samples, so short peaks can be missed; CPU 100 % = one core); host CPU and k6 working set sampled every ~7 s; Seat's `/metrics` scraped before and after each hold run (server-side `seat_hold_duration_seconds` histogram); stage latencies of checkout from the Payment and Booking tables (`payment.created_at`, `captured_at`, `booking.payment_requested_at`, `payment_settled_at`, `updated_at`), which are exact, unlike the k6 poll (coarse by 500 ms). Raw files: `.tmp/loadtest-2026-12-15/` (gitignored).
- **Hold runs (A).** Each VU is one pre-minted user (10,000 tokens). Ramp 0 to 1,000 VUs in 30 s, then to the peak in 60 s, 60 s at peak, 10 s down (`MID_VUS=1000 RAMP_S=60 HOLD_S=60`; 500 VUs: straight to 500). Each run used a fresh 500-seat show (new tokens and a re-seed), so every run started with all seats free. A VU that wins a hold reserves and stops; the others retry after 300-600 ms, so about 1,000-1,200 requests/s is what 1,000-10,000 retrying VUs produce here. Runs at 1,000 (first) and 3,000 VUs had the whole stack running. For 5,000 VUs and above (and for the second 1,000 and the 500 run) I stopped Keycloak, both Ledger containers, the simulator, Booking, Payment, Notification, Catalog, Gateway and MailHog to free memory; Seat, Redis, Postgres, Kafka, Audit, Waiting Room and the JWKS server ran. That is why the 1,000-VU run appears twice.
- **Checkout runs (B).** `checkout.js`, one buyer per VU, hold 1-2 seats, create, tokenize, pay, poll (500 ms). Each size started from empty volumes (`down -v`, then the README steps).

## A. Hot show, hold only

p50/p95/p99 are k6 `hold_latency` over every answered hold attempt (201, 409, 429, 503), which is what the threshold uses. 99.5 % of them are 409s (the show is sold out after the first ~380 holds).

| VUs | requests/s | p50 | p95 | p99 | max | 201 | 409 | 429 | 503 | other |
|---|---|---|---|---|---|---|---|---|---|---|
| 500 | 234 | 7.8 ms | 10.6 ms | **13.4 ms** | 38 ms | 379 | 37,632 | 0 | 0 | 0 |
| 1,000 (full stack) | 1,030 | 30 ms | 108 ms | **168 ms** (miss) | 392 ms | 387 | 168,259 | 0 | 0 | 0 |
| 1,000 (reduced stack) | 1,092 | 13.9 ms | 53.7 ms | **79.8 ms** | 342 ms | 379 | 178,368 | 0 | 0 | 0 |
| 3,000 (full stack) | 1,123 | 1.27 s | 1.70 s | **1.84 s** (miss) | 5.0 s | 381 | 183,986 | 0 | 327 | 0 |
| 5,000 | 1,172 | 2.57 s | 3.02 s | **3.13 s** (miss) | 3.2 s | 395 | 192,284 | 0 | 0 | 0 |
| 10,000 | 1,078 | 5.86 s | 8.58 s | **9.71 s** (miss) | 14.5 s | 382 | 176,530 | 0 | 0 | 5 |

- Successful holds (201) are always fast: k6's `http_req_duration` for expected (non-4xx) answers, which includes the reserve calls, had p99 20 ms at 1,000 VUs.
- All runs: 5xx 0. The 327 503s at 3,000 VUs are Seat failing closed on `redis: connection pool timeout` in the revocation check (invariant 5; logged as `revocation check failed`, 327 lines, matching `seat_hold_requests_total{outcome="unavailable"}`). They did not occur at 5,000 VUs, so they depend on how loaded the host was, not only on the VU count. The 5 "other" at 10,000 VUs are answers with a status outside 201/409/429/503 (`unexpected_status`); the script does not record which, and Seat logged no error. Not investigated.
- **CONFIRM=1 (once, at 1,000 VUs, reduced stack):** hold p50/p95/p99 14.3 / 58.8 / 93.6 ms (passes), 382 holds, 382 reserves, 382 confirms, 0 failures. Seat then held 500 `CONFIRMED` seat rows for that show. (Run at 1,000 because it is the highest step with p99 near the target; not repeated at 5,000.)
- **k6 memory (working set peak):** 0.34 GB at 500, 0.64 GB at 1,000, 1.65 GB at 3,000, 2.7 GB at 5,000, 4.0 GB at 10,000. The host peaked at 93-100 % CPU on all 20 threads from 1,000 VUs upwards; free RAM fell to about 0.5-0.8 GB at 5,000 VUs (Windows memory compression absorbed it; no OOM at any step).

### Resource use (peak of `docker stats` samples)

| VUs | Seat CPU / mem | Redis CPU / mem | Postgres CPU / mem | Kafka CPU |
|---|---|---|---|---|
| 500 | 37 % / 89 MiB | 11 % / 16 MiB | 13 % / 111 MiB | 118 % |
| 1,000 | 159-164 % / 64-98 MiB | 44-48 % / 16 MiB | 22-27 % / 122-190 MiB | 200-224 % |
| 3,000 | 229 % / 99 MiB | 43 % / 21 MiB | 32 % / 198 MiB | 224 % |
| 5,000 | 180 % / 93 MiB | 40 % / 19 MiB | 30 % / 100 MiB | 217 % |
| 10,000 | 504 % / 79 MiB | 52 % / 18 MiB | 31 % / 110 MiB | 169 % |

Seat's Postgres pools were not a bottleneck (`postgres pool` log: hold pool `emptyAcquire` 1, 0.4 s total wait; main pool 3 empty acquires). Redis was far from one core. Seat's memory is tiny.

### Where the time goes (hold)

The server-side histogram `seat_hold_duration_seconds` (time inside Seat's hold handler, scraped before/after each run) against what k6 saw:

| VUs | Seat handler: mean | <= 5 ms | <= 150 ms | k6 p50 / p99 |
|---|---|---|---|---|
| 500 | 1.0 ms | 100 % | 100 % | 7.8 ms / 13 ms |
| 1,000 | 1.5 ms | 99.5 % | 100 % | 14 ms / 80 ms |
| 5,000 | 4.4 ms | 94.9 % | 99.35 % | 2.57 s / 3.13 s |
| 10,000 | 63.6 ms | 79.9 % | 91.1 % | 5.86 s / 9.71 s |

Up to 5,000 VUs Seat answers 99.35 % of holds inside 150 ms, yet the client waits seconds: the queue is in front of Seat's handler. Throughput stays flat at about 1,100-1,170 requests/s from 1,000 to 10,000 VUs while the host CPU is at 93-100 %, so the ceiling of this setup is the laptop (k6, Docker's Windows-to-WSL network path, Seat, Kafka at 2 cores and the rest all share 20 threads), not Redis, Postgres or Seat's pools. I did not isolate which part of that path is the limit (k6 inside the Docker network would separate it; I did not pull a k6 image). At 10,000 VUs Seat itself degrades (504 % CPU, 9 % of holds above 150 ms server-side). A hold p99 for 10,000 users therefore cannot be stated for Seat alone from this machine; what these runs do show is that correctness holds at 10,000 concurrent clients and that Seat's own latency is fine up to about 5,000.

### Reconcile after each hold run

`make reconcile`, after the VUs finished and before the 10-minute reservation deadline released the rows: `RECONCILE OK: 0 discrepancies` after the runs at 500, 1,000, 1,000 (reduced), 1,000 CONFIRM=1, 3,000, 5,000 and 10,000 VUs. Examples: after 10,000 VUs, 1,000 `PENDING_PAYMENT` rows and 1,000 Redis seat keys (two shows still within their deadline); after the CONFIRM run 500 `CONFIRMED` and 1,000 `PENDING_PAYMENT` rows, 1,500 Redis keys. All six `invariants.sql` checks and the four Redis-vs-Postgres checks were 0. Seat's logs showed no `double booking prevented` line in the windows I read (the 3,000 and 10,000 VU runs); the counter was not scraped for every hold run, so for the others the zero rests on the reconcile result.

## B. Checkout

Hold p99 and the confirmation times below are from k6; stage times are from the databases. The old run is `2026-12-13-checkout.md` (commit `24cd2d5`, single-threaded charge worker).

| | old, 500 VUs | **500 VUs** (RAMP 30 s) | **1,000 VUs** (RAMP 30 s) | **1,000 VUs burst** (RAMP 5 s, 1 seat each) |
|---|---|---|---|---|
| Wall time | 68 s | 41.5 s | 41.7 s | 66 s |
| `CONFIRMED` | 376 | 380 | 391 | 500 |
| `FAILED_SEATS_UNAVAILABLE` | 0 | 0 | 0 | 5 |
| VUs without free seats after 20 tries | 124 | 120 | 609 | 495 |
| Unfinished / other failures | 0 | 0 | 0 | 0 |
| 5xx / 429 / 503 | 0 | 0 | 0 | 0 |
| Hold p50 / p95 / **p99** | 17 / 103 / **170 ms** | 11 / 17 / **21.7 ms** | 68 / 188 / **227 ms** (miss) | 326 / 498 / **572 ms** (miss) |
| Create booking p50 / p99 | - / 420 ms | 42 ms / 795 ms | 150 / 631 ms | 1.78 / 5.08 s |
| Create to `AWAITING_PAYMENT` p50 / p99 | - / 452 ms | 55 / 823 ms | 189 / 653 ms | 12.2 / 36.6 s |
| Pay to `CONFIRMED` (k6) p50 / p95 / p99 | 28.2 / 39.8 / 40.4 s | **5.4 / 8.4 / 9.3 s** | 24.9 / 28.9 / 29.9 s | 38.5 / 52.8 / 54.2 s |
| HTTP requests/s | 363 | 233 | 719 | 790 |
| `PAYMENT_BULKHEAD_FULL` retries (Booking to Payment, all retried) | 1 | 21 | 21 | 33 |

The 500-VU run reproduces the old one (same size, same ramp) and is 40 % faster end to end, with confirmation 5x faster at the median. The 1,000-VU runs are not an improvement in the same sense: they push Booking harder than Payment (below).

### Stage latency from the databases (seconds; the requests of `CONFIRMED` bookings only)

| Stage | 500 p50 / p95 / max | 1,000 p50 / p95 / max | burst p50 / p95 / max |
|---|---|---|---|
| Pay accepted to Payment row created (Booking's start-payment step) | 0.01 / 1.74 / 2.20 | 0.06 / 2.03 / 3.94 | 0.13 / **32.4** / 35.2 |
| Payment row to captured (Payment worker + Ledger + simulator) | 0.77 / 1.85 / 2.46 | 3.13 / 3.96 / 4.66 | 2.60 / 12.7 / 13.0 |
| Captured to booking sees the settled payment (Ledger webhook, Payment, Kafka) | 1.08 / 2.68 / 3.11 | 4.41 / 5.94 / 6.38 | 1.79 / 3.80 / 4.62 |
| Settled to `CONFIRMED` (Booking's confirm step, Seat, tickets) | 3.13 / 5.12 / 5.38 | **16.1 / 19.3 / 19.9** | **27.3 / 32.6 / 35.1** |
| Pay accepted to `CONFIRMED` | 5.20 / 8.17 / 9.38 | 24.6 / 28.8 / 29.9 | 37.8 / 52.1 / 55.5 |

Old run, same query (payment row created to captured): median 25 s, p95 35 s. Now 0.77 s (500 VUs) and 2.6-3.1 s (1,000 VUs).

### Payments captured per second

`payment.captured_at` per second (a per-second count, so it includes the arrival pattern):

- 500 VUs: 380 payments captured between 08:34:55 and 08:35:31 (36 s, about 10.5/s on average), at most 48 in one second, the next highest second 29. The old run: 376 in 65 s (about 6/s). In this run the worker kept up with arrivals (payment row to captured 0.77 s median), so 10/s is the arrival rate, not the worker's capacity.
- Burst: 500 payments captured over 52 s (08:40:09 to 08:41:01), about 10-33/s while the backlog was fed, at most 43/s in one second, with gaps of 3-5 s with no capture (08:40:28-31, 08:40:37-40) because Booking's start-payment step delivers them in bursts (below). Payment's own queue did not build up (`payment_worker_in_flight` 0 after, Hikari 20 max with 0 pending and 0 active when sampled; there was no sample during the burst).
- The Payment unit-test figure (31-36/s at 150 ms) is therefore consistent with the peak seconds seen here (43-48/s), but this run does not measure the worker's ceiling, because it never had more due work than it could drain.

### Next bottleneck: Booking's saga sweep

Evidence:

1. In the burst, `pay request to payment row` has p50 0.13 s but p95 32 s, and `settled to CONFIRMED` p50 27 s. Both are Booking steps (`START_PAYMENT`, `CONFIRM_SEATS`) that wait for the saga sweep.
2. `CONFIRMED` timestamps arrive in bursts separated by a 4-5 s gap: burst run, per second `08:40:41: 1, :42: 3, :43: 22, :44: 25, [gap] :49: 16, :50: 54, :51: 48, :52: 46, :53: 38, [gap] :58: 20, :59: 55, :60: 51, ...`; 1,000-VU run, `08:45:14-17` then `08:45:22-26`, `:31-35`, `:40-44`, `:49-51`. That is the pattern of a sweep that works for about 4 s and then waits 5 s.
3. The code: `SagaSweep` runs on a fixed delay of 5 s (`booking.saga.sweep.interval-ms`), claims `BATCH = 2` steps at a time and runs them one after another on one thread, repeating while a batch is full, for at most the 4 s `booking.sweep.budget`. Steps scheduled by consumers (the confirm after `PaymentSettled`) are picked up only by this sweep; only the HTTP request that creates a step runs it inline. Booking was also the busiest container (peak 619 % CPU in the burst, 429-511 % in the other runs).
4. At 500 VUs the same mechanism costs a median 3.1 s (about half of a 5 s tick, plus the step).

Not established: whether the confirm step's Seat call or Booking's database is slower than the sweep schedule. I changed nothing and did not rerun with another interval.

Secondary: the Ledger webhook dispatcher (about 20 rows per 1 s tick per the Payment notes) is consistent with the 1,000-VU run, where captured-to-settled grew to 4.4 s median / 5.9 s p95 (391 captures in about 12 s, above 20/s) against 1.1 s at 500 VUs. It was not isolated (no dispatcher metric). The simulator and Ledger had headroom (simulator peak 102-121 %, ledger-service 95-239 %, ledger-postgres 27 %), and Payment's Hikari pool had no waiters when sampled. No `ERROR`/`WARN` from Payment, Ledger or the simulator in any checkout run; Booking logged only the `payment_create_retry` alerts above (21, 21, 33; Booking's own payment bulkhead, all retried, nothing lost).

### Finding: five reservations hit Postgres's primary key after Redis had granted the hold (burst run)

Run `co-burst` (1,000 VUs, one seat each, 5 s ramp): 505 holds were granted for 500 seats; 5 bookings ended `FAILED_SEATS_UNAVAILABLE` (`SEAT_CONFLICT`), Seat logged `double booking prevented` five times (`seat_double_booking_prevented_total` 5, `seat_reserve_requests_total{outcome="conflict"}` 5), and 500 bookings were confirmed. The `seat_booking` constraint worked as designed: no seat was booked twice, both reconciles are clean, and the 5 users would have been released with no charge. But a customer was told a seat was theirs and then lost it, which the design does not expect at one seat per hold. One related event was logged, `commit failed, outcome unknown: context canceled` for one other booking (`a1f275dd-...`, 08:40:09), followed by `redis repaired from postgres after reserve` 33 s later: a reserve whose HTTP request was cancelled (Booking's 3 s read timeout while Seat was slow) after or during the Postgres commit. That booking confirmed in the end. I have not shown that this explains the 5 conflicts (one unknown commit against five conflicts, on other bookings), so treat the cause as open. It did not occur at 500 or 1,000 VUs with the normal ramp. To investigate: Seat and Booking logs for the burst at `2026-12-15T08:40:09Z` to `08:40:21Z`, and the reserve path of `ReserveSeats` when the caller cancels.

### `docker stats` (peak, MiB / CPU, checkout runs)

| Container | 500 VUs | 1,000 VUs | burst |
|---|---|---|---|
| booking | 348 / 511 % | 356 / 429 % | 433 / 619 % |
| payment | 318 / 192 % | 322 / 163 % | 314 / 253 % |
| ledger-service | 354 / 95 % | 372 / 185 % | 355 / 239 % |
| gateway-simulator | 296 / 102 % | 301 / 110 % | 299 / 121 % |
| notification | 287 / 103 % | 294 / 140 % | 294 / 193 % |
| postgres | 280 / 136 % | 275 / 132 % | 307 / 221 % |
| kafka | 422 / 266 % | 387 / 172 % | 400 / 161 % |
| seat | 40 / 44 % | - | - |
| keycloak | 603 / 1 % | 593 / 1 % | 587 / 2 % |

### Reconcile after each checkout run

| Run | `make reconcile` | `make reconcile MONEY=1` |
|---|---|---|
| 500 VUs | 0 discrepancies (500 seat rows, 500 Redis seat keys, all `CONFIRMED`) | 0 discrepancies, K1-K10 (380 bookings, 500 seat rows, 380 payments, 0 refunds, 500 tickets, 380 ledger postings) |
| 1,000 VUs | 0 discrepancies | 0 discrepancies (391 bookings, 391 payments, 391 ledger postings, 500 tickets) |
| burst | 0 discrepancies | 0 discrepancies (505 bookings, 500 payments, 500 ledger postings, 500 tickets) |

Every booking was final (`CONFIRMED` or `FAILED_SEATS_UNAVAILABLE`) before reconciling; payments were all `SETTLED` via `WEBHOOK`.

## Not run, and limits

- No tuning was done. Nothing was changed in code or configuration between runs; only which containers were running (hold runs, stated above).
- Hold p99 at 10,000 VUs cannot be separated from the cost of running 10,000 VUs of k6 on the same laptop. A second machine (or k6 inside the Docker network) for the load generator was not available.
- Not run: waiting room in the path (pre-minted admission tokens, as before), `waiting-room.js`, Ledger load test, replica scaling, chaos tests, a checkout run at 10,000 VUs, checkout with CONFIRM at 5,000, a repeat of any run to measure variance. 3,000-VU hold had the full stack, 5,000 and above the reduced one, so those two are not strictly comparable in resource use.
- The checkout 1,000-VU and burst runs show Booking's saga sweep, not Payment, as the limit; the 5 s tick and batch size were not varied to prove it.
- Mail delivery was MailHog only (real mail off).
