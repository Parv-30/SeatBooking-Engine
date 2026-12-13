#!/usr/bin/env bash
# Runs the Catalog seed now, sends every upcoming show to Seat again, and waits until Seat has them.
. "$(dirname "$0")/lib.sh"
echo "seed:"

# the republish happens once, at the start of this container
CATALOG_SEED_REPUBLISH=true compose --profile core up -d --no-deps --force-recreate --wait catalog

missing() {
  sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM catalog.show c WHERE c.booking_cutoff > now()
    AND NOT EXISTS (SELECT 1 FROM seat.show_state s WHERE s.show_id = c.show_id::text)"
}
seeded() {
  [ "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM catalog.show")" != 0 ] && [ "$(missing)" = 0 ]
}
assert_succeeds "Seat knows every upcoming show" wait_for 120 seeded
finish
