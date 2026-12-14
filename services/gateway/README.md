# Gateway

[Back to the main README](../../README.md)

The browser's single origin (`127.0.0.1:8088`). It authenticates, rate limits, routes and tags each request with a
correlation id. Java 21, Spring Cloud Gateway on WebFlux. It has no database and no Kafka.

```mermaid
flowchart LR
  B["Browser"] --> F1["Correlation id and one log line"]
  F1 --> F2["CORS and WebSocket origin check"]
  F2 --> F3{"Public read?"}
  F3 -- yes --> RL
  F3 -- no --> JWT["JWT check, else 401"] --> RL["Token bucket per caller, else 429"]
  RL --> Catalog
  RL --> Seat
  RL --> WR["Waiting Room"]
  RL --> Booking
  RL --> Admin["Audit, Payment, Catalog admin APIs"]
  RL -.-> Redis[("Redis")]
```

## Routes

| Route | Paths | Tokens per second / burst |
|---|---|---|
| `catalog` (public, GET and HEAD) | `/v1/movies/**`, `/v1/shows`, `/v1/shows/{showId}`, `/v1/cities` | 20 / 40 |
| `seat-hold` | `/v1/shows/{showId}/holds/**` | 5 / 10 |
| `seat-map` (GET) | `/v1/shows/{showId}/seats`, `/feed` | 10 / 20 |
| `queue` | `/v1/shows/{showId}/queue/**` | 5 / 10 |
| `checkout` | `/v1/bookings/**` | 10 / 20 |
| `admin-audit` | `/admin/v1/audit/**` | 10 / 20 |
| `admin-payment` | `/admin/v1/refunds/**`, `/admin/v1/refund-policies/**`, `/admin/v1/payments/**` | 10 / 20 |
| `admin-catalog` | `/admin/v1/catalog/**` | 10 / 20 |

Nothing under `/internal` or `/v1/provider` is routed, and nothing else under `/admin`.

## Decisions

**Services check again.** The Gateway verifies the token (RS256 or ES256, issuer, audience `seatflow-api`, expiry) and
passes it on. Each service validates it again and checks ownership. Trusting the Gateway alone was rejected.

**Admin roles are not checked here.** The Gateway only authenticates admin routes, so that a refusal reaches the service
and is written to the audit trail.

**The rate limiter fails open.** If Redis does not answer within 200 ms, the request passes and an error is logged. A Redis
outage therefore removes the limit but does not take the Gateway out of service. Holds still fail closed inside Seat.

**Callers are identified by the token subject**, else by socket address. Forwarded headers are not trusted.

**WebSocket token.** A browser cannot set `Authorization` on a WebSocket, so the seat feed offers the token as the
subprotocol `bearer.<jwt>`. That form is accepted on the feed route only and is never logged.

## Behaviour to know about

- 401 answers are `{code, message}`; 429 answers have an empty body.
- A feed upgrade that Seat refuses still upgrades at the Gateway and is then closed, and close codes above 1011 arrive as
  1002. Clients reconnect on any close.

## Configuration

`KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `GATEWAY_ALLOWED_ORIGINS` (default:
the site on 5173 and the console on 5174), `CATALOG_URL`, `SEAT_URL`, `WAITING_ROOM_URL`, `BOOKING_URL`, `AUDIT_URL`,
`PAYMENT_URL`. See [application.yml](src/main/resources/application.yml).

`/actuator/health` and `/actuator/prometheus` need no token.

## Test

```bash
mvn -B verify -pl services/gateway -am    # from the repository root; integration tests need Docker
bash tools/checks/gateway.sh              # smoke check against a running stack
```
