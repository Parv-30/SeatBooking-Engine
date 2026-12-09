-- I2: the admin's provider key rides with the R7 commit, so a worker finishes a retry whose dispatch was lost.
-- M2: queries that find no provider refund for a PENDING one are counted, so the loop is bounded.
ALTER TABLE refund ADD COLUMN retry_provider_key text, ADD COLUMN not_visible_count int NOT NULL DEFAULT 0;
