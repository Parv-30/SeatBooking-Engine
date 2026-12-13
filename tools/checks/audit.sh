#!/usr/bin/env bash
# Audit Service smoke check: readiness, the insert-only grants, and a seat hold reaching the trail.
# Needs the core stack (make up) and the Keycloak dev users.
. "$(dirname "$0")/../lib.sh"
echo "audit:"

http GET "$AUDIT_URL/readyz"
assert_eq "/readyz is 200" "200" "$HTTP_CODE"

app() { sql_as audit_app "$(pw audit APP)" "$1"; }
assert_succeeds "audit_app reads audit_event" app "SELECT count(*) FROM audit_event"
assert_fails_with "audit_app cannot UPDATE audit_event" "permission denied" \
  app "UPDATE audit_event SET kind = 'EVENT' WHERE false"
assert_fails_with "audit_app cannot DELETE audit_event" "permission denied" \
  app "DELETE FROM audit_event WHERE false"
assert_fails_with "audit_app cannot UPDATE processed_event" "permission denied" \
  app "UPDATE processed_event SET at = now() WHERE false"
assert_fails_with "audit_app cannot write migrations" "permission denied" \
  app "INSERT INTO schema_migrations (version, checksum) VALUES ('x','x')"

SHOW="$(uuid)"
if compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 4 >/dev/null 2>&1; then
  ok "seeded show"
else
  bad "could not seed show (is the seat container running?)"; finish; exit 1
fi
http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$(kc_user_token customer1)" '{"seatIds":["A1"],"showVersion":1}' \
  -H "Idempotency-Key: $(uuid)"
assert_eq "hold is created" "201" "$HTTP_CODE"
held() { [ "$(app "SELECT count(*) FROM audit_event WHERE show_id = '$SHOW' AND event_type = 'SeatHeld'")" = "1" ]; }
assert_succeeds "the hold reaches the audit trail within 30 s" wait_for 30 held

finish
