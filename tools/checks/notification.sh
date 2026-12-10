#!/usr/bin/env bash
# Notification service smoke check: auth rules, correlation ID, schema and role isolation, and one real mail: a
# booking made on a hold that does not exist fails at once (BookingFailed), and exactly one message about it must
# arrive in MailHog.
. "$(dirname "$0")/../lib.sh"
echo "notification:"

check_java_service notification "$NOTIFICATION_URL" booking

# The show id is the one of Booking's pricing fixture (services/booking/src/main/resources/pricing-fixture.json).
SHOW=show-demo-1
c1="$(kc_user_token customer1)"

# mails_about <bookingId>: the recipients (comma separated) of the messages whose text names the booking
mails_about() {
  curl -fsS -m 15 "$MAILHOG_URL/api/v2/messages?limit=250" | js '
    const all = JSON.parse(require("fs").readFileSync(0,"utf8")).items || [];
    process.stdout.write(all.filter(m => m.Content.Body.includes(process.argv[1]))
      .map(m => (m.Content.Headers.To || []).join(" ")).join(","));' "$1"
}
mail_arrived() { [ -n "$(mails_about "$1")" ]; }

if compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 40 >/dev/null 2>&1; then
  body="$(printf '{"showId":"%s","showVersion":1,"holdId":"%s","fencing":{"generation":1,"counter":1},"seatIds":["A3"]}' \
    "$SHOW" "$(uuid)")"
  http POST "$BOOKING_URL/v1/bookings" "$c1" "$body" -H "Idempotency-Key: $(uuid)"
  assert_eq "POST /v1/bookings on a hold that does not exist is 201" "201" "$HTTP_CODE"
  booking_id="$(printf '%s' "$HTTP_BODY" | jget bookingId)"
  if [ -n "$booking_id" ]; then
    http GET "$BOOKING_URL/internal/v1/bookings/$booking_id/notification-context" "$(kc_svc_token)"
    assert_eq "another service client cannot read the notification context (403)" "403" "$HTTP_CODE"
    # the inline reserve or the saga sweep fails the booking, the relay publishes, the send worker mails
    wait_for 60 mail_arrived "$booking_id" || true
    sleep 6 # one more worker tick: a second mail would have arrived
    assert_eq "exactly one mail about the failed booking, to its owner" "customer1@seatflow.local" \
      "$(mails_about "$booking_id")"
    assert_eq "its notification row is FAILED and SENT" "FAILED:SENT" "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
      "SELECT string_agg(kind || ':' || status, ',') FROM notification.notification WHERE booking_id = '$booking_id'")"
  else
    bad "no booking id in the answer"
  fi
else
  bad "could not seed the pricing-fixture show (is the seat container running?)"
fi

finish
