#!/usr/bin/env bash
# Booking service smoke check: auth rules, correlation ID, schema and role isolation, and the reserve step against
# the real Seat (hold, create a booking, expect AWAITING_PAYMENT with the seats reserved in Seat).
. "$(dirname "$0")/../lib.sh"
echo "booking:"

check_java_service booking "$BOOKING_URL" payment

# ---- checkout reserve step: a real hold in Seat, a booking on it, the sweep or the inline attempt reserves ----
# The show id is the one of Booking's pricing fixture (services/booking/src/main/resources/pricing-fixture.json).
SHOW=show-demo-1
SEATS='["A1","A2"]'
svc="$(kc_booking_token)"
c1="$(kc_user_token customer1)"

# release_show_rows: frees every reservation of the show in Seat through its service API (a leftover of an earlier run
# would hold A1 and A2 for up to 10 minutes). Versions are read from Seat's own table as the database superuser.
release_show_rows() {
  local row booking versions
  for booking in $(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD"       "SELECT DISTINCT booking_id FROM seat.seat_booking WHERE show_id = '$SHOW' AND status = 'PENDING_PAYMENT'"); do
    versions="$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD"       "SELECT coalesce(json_object_agg(seat_id, ownership_version), '{}') FROM seat.seat_booking WHERE booking_id = '$booking' AND show_id = '$SHOW'")"
    http DELETE "$SEAT_URL/internal/v1/reservations/$booking" "$svc"       "$(printf '{"ownershipVersions":%s,"reason":"SMOKE_CLEANUP"}' "$versions")"
  done
}

if compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 40 >/dev/null 2>&1; then
  ok "seeded the pricing-fixture show $SHOW in Seat"
  release_show_rows

  http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "{\"seatIds\":$SEATS,\"showVersion\":1}" -H "Idempotency-Key: $(uuid)"
  assert_eq "customer1 holds A1 and A2 (201)" "201" "$HTTP_CODE"
  hold_id="$(printf '%s' "$HTTP_BODY" | jget holdId)"
  gen="$(printf '%s' "$HTTP_BODY" | jget fencing.generation)"
  ctr="$(printf '%s' "$HTTP_BODY" | jget fencing.counter)"

  create_body="$(printf '{"showId":"%s","showVersion":1,"holdId":"%s","fencing":{"generation":%s,"counter":%s},"seatIds":%s}'     "$SHOW" "$hold_id" "${gen:-0}" "${ctr:-0}" "$SEATS")"
  http POST "$BOOKING_URL/v1/bookings" "$c1" "$create_body" -H "Idempotency-Key: $(uuid)"
  assert_eq "POST /v1/bookings is 201" "201" "$HTTP_CODE"
  booking_id="$(printf '%s' "$HTTP_BODY" | jget bookingId)"

  # the inline attempt usually answers AWAITING_PAYMENT at once; the sweep (every 5 s) covers a slow Seat
  booking_status() {
    http GET "$BOOKING_URL/v1/bookings/$booking_id" "$c1"
    [ "$HTTP_CODE" = 200 ] && printf '%s' "$HTTP_BODY" | jget status
  }
  status=""
  for _ in $(seq 1 30); do
    status="$(booking_status || true)"
    [ "$status" != AWAITING_PAYMENT ] || break
    sleep 1
  done
  assert_eq "the booking reaches AWAITING_PAYMENT (Seat reserved the seats)" "AWAITING_PAYMENT" "$status"
  booking_status > /dev/null || true
  [ -n "$(printf '%s' "$HTTP_BODY" | jget payBy)" ] && ok "... with a payBy deadline" || bad "... without payBy ($HTTP_BODY)"
  assert_eq "Seat holds both seats for it as PENDING_PAYMENT (durable before any charge)" "2" "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD"     "SELECT count(*) FROM seat.seat_booking WHERE booking_id = '$booking_id' AND status = 'PENDING_PAYMENT'")"
  release_show_rows
else
  bad "could not seed the pricing-fixture show (is the seat container running?)"
fi

finish
