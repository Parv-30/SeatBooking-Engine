#!/usr/bin/env bash
# Audit Service smoke check: readiness, the insert-only grants, a seat hold reaching the trail, and the admin
# search of it (admin only, identifiers masked, recorded).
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
c1="$(kc_user_token customer1)"
http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" '{"seatIds":["A1"],"showVersion":1}' \
  -H "Idempotency-Key: $(uuid)"
assert_eq "hold is created" "201" "$HTTP_CODE"
held() { [ "$(app "SELECT count(*) FROM audit_event WHERE show_id = '$SHOW' AND event_type = 'SeatHeld'")" = "1" ]; }
assert_succeeds "the hold reaches the audit trail within 30 s" wait_for 30 held

SEARCH="$AUDIT_URL/admin/v1/audit/events?showId=$SHOW"
http GET "$SEARCH"
assert_eq "search without a token is 401" "401" "$HTTP_CODE"
http GET "$SEARCH" "$c1"
assert_eq "customer1 search is 403" "403" "$HTTP_CODE"
http GET "$SEARCH" "$(kc_user_token support1)"
assert_eq "support1 search is 403" "403" "$HTTP_CODE"
http GET "$SEARCH" "$(kc_user_token admin1)"
assert_eq "admin1 search is 200" "200" "$HTTP_CODE"
case "$HTTP_BODY" in *'"SeatHeld"'*) ok "the answer has SeatHeld" ;; *) bad "the answer has no SeatHeld" ;; esac
case "$HTTP_BODY" in
  *"$(jwt_claim "$c1" sub)"*) bad "the answer shows the customer id" ;;
  *) ok "the customer id is masked" ;;
esac
recorded() { app "SELECT count(*) FROM audit_event WHERE event_type = 'AuditSearched' AND canonical_payload LIKE '%$SHOW%' AND canonical_payload LIKE '%\"result\":\"$1\"%'"; }
assert_eq "the refused searches are recorded" "2" "$(recorded FORBIDDEN)"
assert_eq "the admin search is recorded" "1" "$(recorded OK)"
assert_succeeds "the trail still verifies" compose exec -T audit /audit -verify

finish
