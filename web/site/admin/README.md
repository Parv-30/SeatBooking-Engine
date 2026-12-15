# Admin console

[Back to the main README](../../../README.md) · [Website](../README.md)

A second Vite entry inside `web/site`, served at `http://localhost:5174/admin/`. It shares the site's design and
dependencies but is a separate bundle: the site neither links to it nor imports it, and a test checks that.

```mermaid
flowchart LR
  A["Admin browser"] -- "sign in as seatflow-admin (PKCE)" --> KC["Keycloak"]
  A --> GW["Gateway: authenticates /admin/v1"]
  GW --> Audit["Audit: search, timeline, recent"]
  GW --> Pay["Payment: refunds, rules, booking money"]
  GW --> Cat["Catalog: screens, shows, add and cancel a show"]
  Audit -- "records each request" --> T[("audit trail")]
  Pay -- "admin.actions" --> T
  Cat -- "admin.actions" --> T
```

## Screens

| Screen | What it does |
|---|---|
| Search | find audit records; every tab opens on a recent list (bookings, shows, masked customers, requests), so no id has to be known |
| Booking trace | one booking's timeline across all services |
| Money | SeatFlow's payment and refunds beside what the Ledger recorded, with a match check |
| Stuck refunds | all refunds, stuck ones first; retry with a reason |
| Refund rules | view the active policy and publish a new version |
| Shows | add a show by picking the film and screen; list the day's shows that have not started and cancel one (a confirm names the show and says every buyer is refunded in full), or send a cancel again |

A show cannot be edited; it can be cancelled until it starts ([plan](../../../docs/plans/2026-12-14-cancel-show.md)).
There is no dead-letter replay.

## Decisions

**Hiding the route is not the control.** Each service checks the `admin` role itself; the role check in the browser only
decides what to draw. The Gateway deliberately checks only that there is a token, so that refusals reach the service and
are audited.

**Every admin action is recorded, reads included**, and writes are idempotent.

**Sensitive actions need a sign-in from the last 5 minutes** (retries, publishing rules, adding a show and cancelling one). The server enforces it.

**The session lives in `sessionStorage`**, so closing the tab ends it. A searched customer id is never put in the address
bar or storage, and customer ids shown are always masked.

## Run

```bash
make up-ledger     # from the repository root, Git Bash
make admin-dev     # stop web-dev first
```

Sign in as `admin1`; the password is `DEV_USER_PASSWORD` in `deploy/compose/.env`. The audit screens need the core stack;
the money and refund screens need the payment provider.

`make web-check` lints, typechecks, tests and builds both the site and the console.
