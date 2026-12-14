-- A cancelled show is kept: it blocks the seeder from recreating its slot and lets a repeat publish again.
-- Forward-only and backward-compatible: the previous app version does not read the column.
ALTER TABLE show ADD COLUMN cancelled_at timestamptz;
