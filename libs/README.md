# Shared libraries

[Back to the main README](../README.md)

Two libraries, each with a Go and a Java side, so that both languages follow the same rules.

```mermaid
flowchart LR
  subgraph events["libs/events: the contract"]
    Schema["JSON Schema: envelope and payloads"] --> GoE["Go module"]
    Schema --> JavaE["Java module"]
    Fix["shared fixtures"] --> GoE
    Fix --> JavaE
    Compat["compatibility checker"] --> Schema
  end
  subgraph platform["libs/platform: the plumbing"]
    J["Java: web, security, outbox, inbox, admin guard"]
    G["Go: logging, HTTP middleware, envelope builder, JWT, admission token, tracing"]
  end
  JavaE --> J
  GoE --> G
  J --> JS["Booking, Payment, Notification, Catalog"]
  G --> GS["Seat, Waiting Room, Audit"]
```

The Gateway uses neither platform library.

| Path | Contents |
|---|---|
| [events/schema](events/schema) | `envelope.v1.json` and one schema per event type |
| [events/fixtures](events/fixtures) | valid and invalid examples read by both languages, including payloads with personal data that must be rejected |
| [events/java](events/java) | Java validator (`dev.seatflow.events`) |
| [platform/java](platform/java) | correlation filter and error shape, JWT resource server and service tokens, outbox writer and relay, inbox guard with retry and dead-letter, lease claims |
| [platform](platform) | Go packages `logx`, `httpx`, `envx`, `authn`, `admission`, `healthcheck`, `tracing` |

Schema changes must be backward compatible, or bump `version`. `make schema-compat` compares against `origin/main`.

```bash
go test ./...                     # in libs/events and in libs/platform
mvn -B verify -pl libs/platform/java -am    # from the repository root
```
