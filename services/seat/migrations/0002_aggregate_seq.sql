-- Per-aggregate event sequence for the transactional outbox. The row for
-- (producer, aggregate_id) is incremented INSIDE the writer's transaction, so
-- aggregateSeq is gapless for committed events and writers of one aggregate
-- serialize on this row until commit.
CREATE TABLE aggregate_seq (
  producer     text   NOT NULL,
  aggregate_id text   NOT NULL,
  seq          bigint NOT NULL CHECK (seq >= 1),
  PRIMARY KEY (producer, aggregate_id)
);
