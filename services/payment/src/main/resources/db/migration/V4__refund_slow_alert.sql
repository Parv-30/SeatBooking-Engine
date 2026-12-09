-- A refund unsettled for over an hour is alerted once (RFC 0002 5.3); the row says it was, so replicas do not repeat it.
ALTER TABLE refund ADD COLUMN slow_alerted_at timestamptz;
