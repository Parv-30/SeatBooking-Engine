# Cut for now, wanted later

Decided by the owner on 2026-12-07 to keep the project a finishable size. Anything here can come back as its own piece of work.

## Cut (decided)

| # | Cut | What we do instead | To bring it back later |
|---|---|---|---|
| 1 | Wallet: wallet payments, top-ups, balance and limits | Card payments only; refunds go back to the card | Provider wallet accounts and top-up API, SeatFlow `wallet_topup` and endpoints. Agreed limits: top-up ₹100 to ₹10,000, balance at most ₹20,000, never blocking a refund |
| 2 | Ledger admin screens (the separate "bank dashboard"), its login, and customer names/emails stored in the Ledger | Money is checked through the provider's report API; an admin view of payments and refunds belongs in SeatFlow's admin console (sub-project 7) | The old screens are in the original Ledger; the history rewrite (plan task A2c) removes them from this repository, apart from the local bundle that step makes. Agreed rules: names masked by default, reveal is admin-only and recorded, never in logs |
| 3 | Door scanning (ticket redemption) | Tickets are still issued as a signed QR code by email; nothing scans them | A redeem endpoint for the `support` role with a single-use update. Agreed window: 2 hours before the show to 4 hours after |
| 4 | Admin cancelling a single booking with a full refund | Only the customer can cancel, on the refund slabs | An admin endpoint: reason required, audited with the admin's identity |
| 5 | Extra refund of the fee when a show is cancelled after the customer already cancelled | Not needed while show cancellation is cut | Second refund with key `refund:{bookingId}:topup`, total never above the payment |
| 6 | Show cancel and reschedule | A show, once on sale, is not changed. The 100% refund for "paid but seats could not be confirmed" stays | Catalog publishes the new show version; Booking cancels affected bookings with 100% refunds (reschedule = cancel plus refund). The Seat service already handles show versions |
| 7 | Standalone Ledger load test and the revenue-account sharding decision | The Ledger is exercised by the end-to-end load run | Load test the provider alone; shard the revenue account by booking reference if it is a bottleneck |
| 8 | Network failure tests for sub-project 3 (Toxiproxy) | The Ledger failure tests and each service's integration tests stay | Add Redis loss, Kafka outage, payment timeout and crash-mid-checkout cases in sub-project 8 |

## Suggested, not decided (still in the plan)

- Real movie data from TMDB (sub-project 5)
- A smaller website and admin console (sub-projects 6 and 7)
- Fewer failure tests in the final stage (sub-project 8)

## Postponed, still wanted

- The seat load test (k6) from sub-project 2
