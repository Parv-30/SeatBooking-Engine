# Ledger (SeatFlow's payment provider)

A fork of Ledger Platform V6, cut down to what SeatFlow uses. SeatFlow treats it as an external
payment provider.

## What is kept

| Part | Contents |
|---|---|
| `ledger-service` | double-entry accounts, transactions, reversals, reconciliation |
| `gateway-simulator` | card tokenization ([its README](gateway-simulator/README.md)) and the upstream bank rail (deposits, withdrawals); charges are not built yet |

The Compose stack is these two services, their Postgres databases and RabbitMQ. The Holds, FX and
Transaction Processor integrations stay in the code, switched off by `HOLDS_ENABLED`,
`FX_ENABLED`, `FX_TRANSFER_SWEEP_ENABLED` and `LEDGER_OUTBOX_ENABLED`.

## Run

From Git Bash, in this directory:

```
make env up smoke-test
make down          # also deletes the data volumes
```

`make env` copies the placeholders in `.env.example` to `.env`; credentials are read from there
only. Host ports (all on 127.0.0.1) can be overridden with `LEDGER_HOST_PORT` (8090),
`GATEWAY_SIM_HOST_PORT` (8084), `SIM_PUBLIC_HOST_PORT` (8085, card tokenization),
`LEDGER_DB_HOST_PORT` (5433), `RABBITMQ_HOST_PORT` (5672) and
`RABBITMQ_UI_HOST_PORT` (15672). SeatFlow's Seat service also defaults to 8090.

Tests: `mvn -B verify` (needs Docker).
`bash check-no-literal-secrets.sh` fails if a credential is written into the repository.

## Not working yet

- The simulator's withdrawal flow relied on the removed Transaction Processor's events. The plan
  does not revive it; SeatFlow's deployment will switch the legacy flows off.
- `ledger-service` has no authentication beyond its loopback-only port until Part B Task 7.

`BUG_REPORT.md` is the upstream audit of the previous version and still names removed parts.
Task numbers refer to `docs/superpowers/plans/2026-12-07-booking-payment-ledger-part-b.md`.
