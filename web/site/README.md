# Website

[Back to the main README](../../README.md) · [Admin console](admin/README.md) · [Design direction](../DESIGN.md)

The customer site: React 19, TypeScript and Vite, desktop only (at least 1100 px wide), on `http://localhost:5173`.

```mermaid
flowchart LR
  subgraph site["web/site/src"]
    Pages["pages"] --> Lib["lib: pure logic, unit tested"]
    Pages --> Api["api clients"]
    Pages --> Auth["auth (PKCE)"]
  end
  Auth --> KC["Keycloak"]
  Api -- "everything SeatFlow" --> GW["Gateway"]
  Api -- "card number only" --> Sim["Card simulator tokenize route"]
  GW -- "WebSocket seat feed" --> Pages
```

Pages: home, browse and search, film, live seat picker, waiting room, checkout, tickets with QR, my bookings, profile.

## Booking a seat

```mermaid
sequenceDiagram
  participant U as Browser
  participant G as Gateway
  participant T as Card simulator
  U->>G: snapshot, then WebSocket feed
  U->>G: hold seats (Idempotency-Key)
  U->>G: create booking, key create-holdId
  U->>T: tokenize the card
  U->>G: pay, key pay-bookingId
  loop until final
    U->>G: read the booking
  end
  U->>G: tickets
```

## Decisions

**The live map is never guessed.** Any version other than the next one, or an explicit resync, fetches a new snapshot.
Expired holds are also aged out locally.

**Retries are safe.** Idempotency keys come from what is being acted on (`create-{holdId}`, `pay-{bookingId}`,
`cancel-{bookingId}`), and a hold is remembered until Booking has answered, so a lost response does not lose the seats.

**No false claims on screen.** A payment or refund is shown only when the booking proves it.

**The card number goes to one place**, the tokenize route. A browser test checks this.

**Sign-up and sign-in are Keycloak's pages**, themed to match, with email verification and password reset.

**Posters load with `crossorigin="anonymous"`**, never as a CSS background, because the image CDN sends its CORS header
only to requests that carry an `Origin`, and a cached response without it breaks later images.

This product uses the TMDB API but is not endorsed or certified by TMDB. The TMDB logo is not added yet.

## Run

From the repository root, in Git Bash:

```bash
make up-ledger seed    # backend with the payment provider, and shows
make web-env           # writes .env.local with the simulator's publishable key
make web-dev           # npm ci, then the dev server
```

Test card `4111 1111 1111 1111` succeeds, `4000 0000 0000 0002` is declined.
Variables are listed in [.env.example](.env.example).

## Test

```bash
make web-check    # lint, typecheck, unit tests, build (site and console); no backend needed
make web-e2e      # Playwright: sign up, book two seats, cancel until refunded; needs the running stack
```
