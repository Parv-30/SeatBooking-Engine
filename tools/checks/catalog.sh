#!/usr/bin/env bash
# Catalog smoke check: readiness, auth rules, public browsing, seeded shows known to Seat, schema and role isolation.
. "$(dirname "$0")/../lib.sh"
echo "catalog:"

http GET "$CATALOG_URL/actuator/health/readiness"
assert_eq "readiness is 200" "200" "$HTTP_CODE"
c1="$(kc_user_token customer1)"
http GET "$CATALOG_URL/internal/v1/probe"
assert_eq "no token on /internal/v1/probe is 401" "401" "$HTTP_CODE"
http GET "$CATALOG_URL/internal/v1/probe" "$c1"
assert_eq "customer1 on /internal/v1/probe is 403" "403" "$HTTP_CODE"

# browsing needs no token; nothing else is open
http GET "$CATALOG_URL/v1/cities"
assert_eq "browse needs no token" "200" "$HTTP_CODE"
http POST "$CATALOG_URL/v1/shows" "" '{}'
assert_eq "POST on a public route still needs a token" "401" "$HTTP_CODE"
listed() { http GET "$CATALOG_URL/v1/shows?city=Mumbai&size=5"; [ -n "$(printf '%s' "$HTTP_BODY" | jget items.0.showId)" ]; }
assert_succeeds "seeded shows are searchable" wait_for 60 listed

# one show end to end: Seat heard of it through catalog.events, and only Booking may read its price
show="$(catalog_show)" || show=""
if [ -n "$show" ]; then
  ok "Seat knows a seeded show (ShowUpserted arrived)"
  http GET "$CATALOG_URL/v1/shows/$show"
  assert_eq "one show is public" "200" "$HTTP_CODE"
  http GET "$CATALOG_URL/internal/v1/shows/$show/pricing" "$(kc_booking_token)"
  assert_eq "seatflow-booking reads its pricing" "200" "$HTTP_CODE"
  assert_eq "... on sale" "ON_SALE" "$(printf '%s' "$HTTP_BODY" | jget status)"
  http GET "$CATALOG_URL/internal/v1/shows/$show/pricing" "$(kc_svc_token)"
  assert_eq "another service client cannot (403)" "403" "$HTTP_CODE"
else
  bad "Seat knows no seeded show (run make seed)"
fi

assert_succeeds "catalog_app can read its own outbox" \
  sql_as catalog_app "$(pw catalog APP)" "SELECT count(*) FROM outbox"
assert_fails_with "catalog_app cannot CREATE TABLE" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "CREATE TABLE smoke_forbidden (id int)"
assert_fails_with "catalog_app cannot read the booking schema" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "SELECT * FROM booking.outbox"
assert_fails_with "catalog_app cannot write flyway_schema_history" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "DELETE FROM flyway_schema_history WHERE installed_rank < 0"

finish
