# Catalog

[Back to the main README](../../README.md)

Movies, venues, screens, shows and prices. Java 21 and Spring Boot, port `127.0.0.1:8098`.

```mermaid
flowchart LR
  TMDB["TMDB API (optional)"] --> Imp["Movie import, at most daily"]
  Sample["8 made-up movies"] --> Imp
  Plan["seed-plan.json"] --> Seed["Show seeder, hourly tick"]
  Imp --> PG[("movie, venue, screen, seat_template, show, show_price, outbox")]
  Seed --> PG
  PG --> Relay["Outbox relay"] --> K[("catalog.events")] --> Seat["Seat: show state and seat layout"]
  Browser["Browser via Gateway"] --> Browse["Public browse and search"] --> PG
  Booking["Booking"] --> Price["Internal pricing"] --> PG
  Admin["Admin console via Gateway"] --> Add["Screens list and add show"] --> PG
```

## API

| Method and path | Access |
|---|---|
| `GET /v1/movies`, `GET /v1/movies/{movieId}` | public |
| `GET /v1/shows`, `GET /v1/shows/{showId}` | public |
| `GET /v1/cities` | public |
| `GET /internal/v1/shows/{showId}/pricing` | Booking only |
| `GET /admin/v1/catalog/screens` | admin |
| `POST /admin/v1/catalog/shows` | admin, sign-in under 5 min old |

Public means GET and HEAD without a token.

## Data

The seed plan creates 3 venues and 6 screens, one of them a large 500-seat screen with a hot evening slot, and keeps 7 days
of shows ahead. Each show is written with its prices and a `ShowUpserted` event in one transaction. Show ids are derived
from screen and start time, so running the seeder again creates nothing twice.

## Decisions

**Generated venues, real films.** Venues and shows are generated, not typed in. Films come from TMDB when `TMDB_API_KEY` is
set; without it, or when TMDB fails on an empty table, made-up films are used, so the project runs without any account. A
TMDB failure keeps the cached rows.

**An admin can add a show.** The `Idempotency-Key` (a UUID) becomes the show id, so a repeat is harmless and the same key
for a different show is refused. Every tier of the screen needs a price. The start must be before its booking cutoff and
within 60 days, and no two shows of a screen may start within 3 hours of each other; the seeder follows the same rule under
the same per-screen database lock.

**Shows are not edited.** `show_version` stays 1. Cancel and reschedule are not built (cancel is planned, see
[the plan](../../docs/plans/2026-12-14-cancel-show.md)).

**Search is Postgres full-text on the title.** A separate search engine is not needed at this size.

**Price is read by Booking, not trusted from the client.** If Catalog is down, new bookings are refused.

`CATALOG_SEED_REPUBLISH=true` (or `make seed`) sends every upcoming show again, which repairs a Seat that lost its rows.

This product uses the TMDB API but is not endorsed or certified by TMDB. The TMDB logo is not shown yet.

## Configuration and tests

`CATALOG_DB_URL` and passwords, `KAFKA_BROKERS`, Keycloak URLs, `TMDB_API_KEY`, `CATALOG_SEED_REPUBLISH`. See
[application.yml](src/main/resources/application.yml) and [seed-plan.json](src/main/resources/seed-plan.json).

```bash
mvn -B verify -pl services/catalog -am    # from the repository root; integration tests need Docker
bash tools/checks/catalog.sh              # against a running stack
```
