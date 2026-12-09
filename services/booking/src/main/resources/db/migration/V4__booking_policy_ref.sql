-- Which policy version a booking was quoted under (project-rules.md section 4: the full slab snapshot stays in
-- refund_policy_snapshot; these two columns only name it, for audit and support). Nullable: forward-only, and
-- backward-compatible with the previous app version, which does not write them. V3 is applied and never edited.
ALTER TABLE booking ADD COLUMN refund_policy_id uuid, ADD COLUMN refund_policy_version int;
ALTER TABLE booking ADD CONSTRAINT booking_policy_version_positive
  CHECK (refund_policy_version IS NULL OR refund_policy_version > 0);
