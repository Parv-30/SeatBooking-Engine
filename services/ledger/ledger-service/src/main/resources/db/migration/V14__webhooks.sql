-- Webhooks owed to merchants: written with the change they report, delivered by a poller.

CREATE TABLE webhook_event (
  id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant, type text NOT NULL, body text NOT NULL,
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DELIVERED','DEAD')),
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(), delivered_at timestamptz);
CREATE INDEX webhook_due_idx ON webhook_event (next_attempt_at) WHERE status = 'PENDING';
