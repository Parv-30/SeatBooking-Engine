-- One mail per booking and kind (RFC 0002 sections 4.1 and 10). V2 is the applied schema-history protection (never
-- edited), so this is V3. No name, address, ticket token or mail body is stored here: the worker reads them from
-- Booking when it sends. correlation_id and trace_id are those of the event that asked for the mail.
CREATE TABLE notification (
  booking_id uuid NOT NULL,
  kind text NOT NULL CHECK (kind IN
    ('CONFIRMED','FAILED','EXPIRED','COMPENSATING','CANCELLED','REFUNDED','REFUND_SETTLED')),
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT','UNDELIVERABLE')),
  retry_count int NOT NULL DEFAULT 0, next_retry_at timestamptz DEFAULT now(), lease_owner text,
  lease_expires_at timestamptz, sent_at timestamptz, id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
  correlation_id text, trace_id text,
  PRIMARY KEY (booking_id, kind));
CREATE INDEX notification_due ON notification (next_retry_at) WHERE status = 'PENDING';
