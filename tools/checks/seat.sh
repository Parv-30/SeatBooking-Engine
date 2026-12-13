#!/usr/bin/env bash
# Seat Service smoke check: readiness, auth, hold conflict, reserve/confirm/release contract.
# Needs the core stack (make up) and the Keycloak dev users.
. "$(dirname "$0")/../lib.sh"
echo "seat:"

hold_body() { printf '{"seatIds":["%s"],"showVersion":1}' "$1"; }

http GET "$SEAT_URL/readyz"
assert_eq "/readyz is 200" "200" "$HTTP_CODE"

# A fresh, non-hot show with 40 seats (A1..B20) per run, seeded through the service's own CLI.
SHOW="$(uuid)"
if compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 40 >/dev/null 2>&1; then
  ok "seeded non-hot show"
else
  bad "could not seed show (is the seat container running?)"; finish; exit 1
fi

c1="$(kc_user_token customer1)"
c2="$(kc_user_token customer2)"
svc="$(kc_svc_token)"
booking_svc="$(kc_booking_token)"
c1_id="$(jwt_claim "$c1" sub)"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "unauthenticated hold is 401" "401" "$HTTP_CODE"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$svc" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "service token cannot use the customer hold API (403)" "403" "$HTTP_CODE"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "customer1 holds A1 (201)" "201" "$HTTP_CODE"
hold_id="$(printf '%s' "$HTTP_BODY" | jget holdId)"
gen="$(printf '%s' "$HTTP_BODY" | jget fencing.generation)"
ctr="$(printf '%s' "$HTTP_BODY" | jget fencing.counter)"
[ -n "$hold_id" ] && ok "hold response carries holdId and fencing" || bad "hold response lacks holdId"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c2" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "customer2 holding the same seat is 409" "409" "$HTTP_CODE"
case "$(printf '%s' "$HTTP_BODY" | jget seatIds)" in *A1*) ok "conflict lists A1" ;; *) bad "conflict does not list A1 ($HTTP_BODY)" ;; esac

http GET "$SEAT_URL/v1/shows/$SHOW/seats" "$c2"
assert_eq "seat snapshot is 200" "200" "$HTTP_CODE"

booking="smoke-$(uuid)"
deadline="$(js 'process.stdout.write(new Date(Date.now()+10*60*1000).toISOString())')"
reserve_body="$(printf '{"bookingId":"%s","showId":"%s","holdId":"%s","userId":"%s","showVersion":1,"fencing":{"generation":%s,"counter":%s},"deadline":"%s"}' \
  "$booking" "$SHOW" "$hold_id" "$c1_id" "${gen:-0}" "${ctr:-0}" "$deadline")"

http POST "$SEAT_URL/internal/v1/reservations" "$c1" "$reserve_body"
assert_eq "customer token cannot reserve (403)" "403" "$HTTP_CODE"
http POST "$SEAT_URL/internal/v1/reservations" "$svc" "$reserve_body"
assert_eq "another service client cannot reserve (403)" "403" "$HTTP_CODE"

http POST "$SEAT_URL/internal/v1/reservations" "$booking_svc" "$reserve_body"
assert_eq "service reserve is 200" "200" "$HTTP_CODE"
ov="$(printf '%s' "$HTTP_BODY" | jget seats.0.ownershipVersion)"
versions="$(printf '{"ownershipVersions":{"A1":%s}}' "${ov:-0}")"

http POST "$SEAT_URL/internal/v1/reservations/$booking/confirm" "$booking_svc" "$versions"
assert_eq "confirm is 200" "200" "$HTTP_CODE"
http POST "$SEAT_URL/internal/v1/reservations/$booking/confirm" "$booking_svc" "$versions"
assert_eq "replayed confirm is 200 (idempotent)" "200" "$HTTP_CODE"
assert_eq "replay reports alreadyConfirmed" "true" "$(printf '%s' "$HTTP_BODY" | jget alreadyConfirmed)"

http DELETE "$SEAT_URL/internal/v1/reservations/$booking" "$booking_svc" "$versions"
assert_eq "release without a reason is refused (400)" "400" "$HTTP_CODE"
http DELETE "$SEAT_URL/internal/v1/reservations/$booking" "$booking_svc" \
  "$(printf '{"ownershipVersions":{"A1":%s},"reason":"PAYMENT_FAILED"}' "${ov:-0}")"
assert_eq "release of a CONFIRMED seat with a non-cancel reason is refused (409)" "409" "$HTTP_CODE"

# The snapshot reads seat_booking in Postgres first, so state CONFIRMED proves the
# durable row (not just a lingering Redis hold) is what keeps the seat unavailable.
http GET "$SEAT_URL/v1/shows/$SHOW/seats" "$c2"
a1_state="$(printf '%s' "$HTTP_BODY" | js 'let o; try { o = JSON.parse(require("fs").readFileSync(0,"utf8")); } catch (e) { process.exit(0); }
  const s = (o.seats || []).find((x) => x.seatId === "A1"); if (s) process.stdout.write(s.state);')"
assert_eq "snapshot shows A1 as CONFIRMED (Postgres row)" "CONFIRMED" "$a1_state"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c2" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "confirmed seat cannot be held by another user (409)" "409" "$HTTP_CODE"

finish
