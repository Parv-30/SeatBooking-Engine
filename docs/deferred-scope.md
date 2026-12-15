# Cut for now, wanted later

Decided by the owner on 2026-12-07 to keep the project a finishable size. Anything here can come back as its own piece of work.

## Cut (decided)

| # | Cut | What we do instead | To bring it back later |
|---|---|---|---|
| 1 | Wallet: wallet payments, top-ups, balance and limits | Card payments only; refunds go back to the card | Provider wallet accounts and top-up API, SeatFlow `wallet_topup` and endpoints. Agreed limits: top-up ₹100 to ₹10,000, balance at most ₹20,000, never blocking a refund |
| 2 | Ledger admin screens (the separate "bank dashboard"), its login, and customer names/emails stored in the Ledger | Money is checked through the provider's report API; an admin view of payments and refunds belongs in SeatFlow's admin console (sub-project 7) | The old screens are in the original Ledger; the history rewrite (plan task A2c) removes them from this repository, apart from the local bundle that step makes. Agreed rules: names masked by default, reveal is admin-only and recorded, never in logs |
| 3 | Door scanning (ticket redemption) | Tickets are still issued as a signed QR code by email; nothing scans them | A redeem endpoint for the `support` role with a single-use update. Agreed window: 2 hours before the show to 4 hours after |
| 4 | Admin cancelling a single booking with a full refund | Only the customer can cancel, on the refund slabs | An admin endpoint: reason required, audited with the admin's identity |
| 5 | Extra refund of the fee when a show is cancelled after the customer already cancelled | A customer who cancelled on the slabs before the show was cancelled keeps that decision and its fee (owner decision, 2026-12-14, answer to open question 1 of the cancel-show plan): a top-up needs a second refund per booking | Second refund with key `refund:{bookingId}:topup`, total never above the payment |
| 6 | Show reschedule | An admin can cancel a show (built 2026-12-14: every live booking is refunded 100% with no fee, `docs/plans/2026-12-14-cancel-show.md`) until its start; a reschedule is a cancel plus a new show. A show on sale is not otherwise changed | Catalog publishes a new show version; Booking moves the affected bookings. The Seat service already handles show versions |
| 7 | Standalone Ledger load test and the revenue-account sharding decision | The Ledger is exercised by the end-to-end load run | Load test the provider alone; shard the revenue account by booking reference if it is a bottleneck |
| 8 | Network failure tests for sub-project 3 (Toxiproxy) | The Ledger failure tests and each service's integration tests stay | Add Redis loss, Kafka outage, payment timeout and crash-mid-checkout cases in sub-project 8 |

## Cut from sub-project 4 (audit and observability)

Decided by the owner on 2026-12-13. A resume project, not a production system.

| # | Cut | What we do instead | To bring it back later |
|---|---|---|---|
| 9 | Unmasking personal data in the audit API | Customer ids are always masked | An admin-only unmask endpoint that writes its own audit record |
| 10 | Audit search by seat, time range or event type | Search by booking, show, user and correlation id, plus the booking timeline | Indexes on the columns and more filters |
| 11 | Dead-letter replay | Dead-letter topics are inspected with the Kafka tools | Admin console (sub-project 7), replay with the original `eventId` |
| 12 | Admin console screens for audit | The admin query API only | Sub-project 7 |
| 13 | Business, Saga health and Infrastructure dashboards | One dashboard on seat contention with a few business panels | Add dashboards from the same metrics |
| 14 | SLO burn, dead-letter growth and consumer lag alerts; Alertmanager and notifications | Three alerts (audit chain broken, double-booking attempt, stuck bookings), shown in Prometheus and Grafana | Alertmanager with a receiver and more rules |
| 15 | Checkpoint storage away from the machine | A signed file in a Docker volume outside the database | Copy checkpoints to separate, write-once storage; rotate the signing key |

Gaps noted while building sub-project 4, not yet decided by the owner:

| # | Gap | What we do instead | To close it |
|---|---|---|---|
| 16 | An alert for a service being down (with the audit service down, its alert has nothing to scrape and stays silent) | Compose restarts the container; Prometheus shows the failed scrape | An `up == 0` rule |
| 17 | Dashboard screenshot in the repository | The dashboard is provisioned from its JSON file | Capture one during a demo run |

## Cut from sub-project 5 (catalog)

| # | Cut | What we do instead | To bring it back later |
|---|---|---|---|
| 18 | Admin screens and APIs to create or edit venues and screens, and to edit shows (adding a show was built on 2026-12-14) | `seed-plan.json`, the hourly seeder and the console's Shows page | Admin APIs with the admin console (sub-project 7) |
| 19 | Editing a show on sale (see also 6) | Shows are insert-only apart from the cancel: `show_version` is 1, or 2 once cancelled | As in row 6 |
| 20 | A separate search read model or search engine | Queries over the Catalog tables, full-text on the title only | A read table or OpenSearch if search gets slow |
| 21 | Closing a show in Seat at the booking cutoff | Booking refuses it (`SHOW_CHANGED`); Seat still accepts a hold, which expires | Publish `CLOSED` with a new version at the cutoff |
| 22 | Removing past shows and old TMDB rows | They stay; `make reset` clears them. TMDB allows caching for six months | A purge job |
| 23 | Hosting posters | The browser loads them from TMDB's image host | Download and serve them |
| 24 | Caching browse answers for when search is down | None | A short-lived cache in the gateway or the site |
| 25 | Show name, venue and time in the mails | Unchanged mails | Notification reads them from Catalog |

## Payment provider view in the admin console (owner, 2026-12-14)

The owner approved it on 2026-12-14: per booking, SeatFlow's payment and refund beside the provider's own records, read through the Ledger's public API only (built: `/admin/bookings/{bookingId}/money`). Row 2 still stands for the Ledger's old screens, its login and customer names in the Ledger. Not shown, because the merchant API does not expose them: the debit and credit lines per account. To add them later, the Ledger's public contract would have to change.

## Dropped by the owner (2026-12-14)

| # | Dropped | What we do instead | To bring it back later |
|---|---|---|---|
| 26 | Kubernetes: Helm charts, kind/k3d, HPA on Seat, Waiting Room and Booking, the replica-scaling results, the kind smoke test in CI and mTLS between services | Docker Compose is the only deployment. The load test publishes throughput and p95/p99 hold latency on Compose | Charts under `deploy/helm` with probes, limits and an HPA, then repeat the load test on the cluster |

## Suggested, not decided (still in the plan)

- A smaller website and admin console (sub-projects 6 and 7)
- Fewer failure tests in the final stage (sub-project 8)

## Postponed, still wanted

- The seat load test (k6) from sub-project 2

## Real email and account pages (owner, 2026-12-14)

Built: opt-in Gmail delivery (`make up-realmail`), e-mail verification, password reset and the Keycloak theme. Still open: the owner's live test of Gmail delivery; record its result here.

## Seat: a genuine unknown commit at reserve (owner approved the change 2026-12-15, built)

Built as RFC 0001 erratum 7 (commit `6badaf7`): when the `COMMIT` of `ReserveSeats` has an unknown outcome (connection lost during the commit), Seat puts the hold back to `HELD` at its original expiry (not extended) and, if the booking's rows are already visible, repairs Redis at once. A retry then finds the hold in both cases: it replays the rows if the commit landed, or commits normally if it did not. Tested with fault injection on real Redis and Postgres; **not** yet confirmed under a load or chaos run, because a genuine unknown commit could not be provoked on the laptop. Residual: if the commit landed and nobody retries before the hold's own expiry, the rows stay `PENDING_PAYMENT` until the expiry sweeper frees them, and a new hold on those seats loses at reserve (`SEAT_CONFLICT`, stopped by the primary key).

Still open from the same finding: `finishRedis` is best effort (if both `ToReserved` and the marker repair fail after a commit, the keys fall back to the 10 s TTL and nothing repairs them; a durable fix needs a `redis_repair`-style row written in the reserve transaction, so a schema change), and `make reconcile` compares Redis to Postgres in one direction only (the checkout rerun checked the reverse by hand with a read-only query).
