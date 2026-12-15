# Notification

[Back to the main README](../../README.md)

Sends tickets and notices by email. Java 21 and Spring Boot, port `127.0.0.1:8094`. It has no business endpoints.

```mermaid
sequenceDiagram
  participant K as Kafka
  participant N as Consumer
  participant DB as notification table
  participant W as Send worker (every 5 s)
  participant B as Booking
  participant M as SMTP

  K->>N: booking.events, payment.events
  N->>DB: insert one row per booking and kind
  W->>DB: claim due rows with a lease
  W->>B: read contact data and ticket tokens
  W->>M: send (plain text and HTML, one QR per ticket)
  alt accepted
    W->>DB: SENT
  else temporary failure
    W->>DB: back off from 500 ms up to 5 min, alert after 5 attempts
  else mailbox refused for good
    W->>DB: UNDELIVERABLE
  end
```

Kinds: `CONFIRMED`, `FAILED`, `EXPIRED`, `COMPENSATING`, `CANCELLED`, `REFUNDED`, `REFUND_SETTLED`.

When Booking says the show was cancelled, a `CONFIRMED` mail is closed unsent, and the `CANCELLED` mail (fee 0) says the
show was cancelled and names no fee, as do the `FAILED`, `EXPIRED` and `COMPENSATING` mails.

## Decisions

**The consumer only records.** Sending is a separate worker, so a slow or dead mail server never stalls a Kafka partition.

**No personal data stored.** The table holds ids, status and retry times. Name, address and tickets are read from Booking at
send time, with a token only this service may use, and are never logged.

**At least once.** A crash between the SMTP accept and the `SENT` update sends the mail again. Losing a ticket mail was
judged worse.

**State is checked at send time.** A confirmation for a booking that is no longer confirmed is closed unsent.

**MailHog by default.** Real delivery through Gmail is opt-in (`make up-realmail`); targets that generate traffic refuse to
run while it is on, and with a real server, reserved test domains are refused. Real delivery is not covered by automated
checks.

The mail design is in `MailTemplate` (tables and inline styles, no remote resources) and matches the website. A requeue of
an `UNDELIVERABLE` mail is a manual database update.

## Configuration

`NOTIFICATION_DB_URL` and passwords, `KAFKA_BROKERS`, Keycloak URLs, `BOOKING_BASE_URL`, `SMTP_HOST`, `SMTP_PORT`,
`SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_AUTH`, `SMTP_STARTTLS`, `MAIL_FROM`. See
[application.yml](src/main/resources/application.yml). A mail outage does not make the service unhealthy.

## Test

```bash
mvn -B verify -pl services/notification -am    # from the repository root; integration tests need Docker
bash tools/checks/notification.sh              # against a running stack
```
