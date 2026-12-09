#!/usr/bin/env bash
# Payment service smoke check: auth rules, correlation ID, schema and role isolation, and (when the
# ledger profile is up) a real round trip to the payment provider with the decline test card, so no
# money moves and reconciliation stays clean. The provider part needs the ledger profile (make up-ledger):
# when ledger-postgres is not running it is SKIPPED with a note (not a failure), so core-only `make smoke`
# stays green; CI runs `make up-ledger smoke smoke-ledger`, where it runs for real.
. "$(dirname "$0")/../lib.sh"
echo "payment:"

check_java_service payment "$PAYMENT_URL" booking

# ---- provider round trip: tokenize at the simulator, create a payment as Booking, see it fail,
# and see the Ledger's webhook delivered to Payment (URL and signature secret match) ----
PROFILES=(--profile core --profile ledger)
if [ -n "$(compose "${PROFILES[@]}" ps --status running -q ledger-postgres 2>/dev/null | tr -d '\r')" ]; then
  CARD_DECLINE='{"number":"4000000000000002","expiryMonth":12,"expiryYear":2030,"cvc":"123"}'

  http POST "$SIM_PUBLIC_URL/v1/card-tokens" "" "$CARD_DECLINE" -H "Authorization: Bearer $LEDGER_PUBLISHABLE_KEY"
  assert_eq "tokenize the decline test card at the simulator is 201" "201" "$HTTP_CODE"
  card_token="$(printf '%s' "$HTTP_BODY" | jget token)"

  # seatflow-booking is the only caller /internal/v1/payments accepts
  booking_token="$(curl -fsS -m 15 -X POST "$KC_BASE/realms/seatflow/protocol/openid-connect/token" \
    -d grant_type=client_credentials -d client_id=seatflow-booking \
    --data-urlencode "client_secret=$BOOKING_CLIENT_SECRET" 2>/dev/null | jget access_token)" || booking_token=""
  [ -n "$booking_token" ] && ok "seatflow-booking gets a service token" || bad "seatflow-booking gets no service token"

  booking_id="$(uuid)"
  pay_by="$(js 'process.stdout.write(new Date(Date.now()+5*60*1000).toISOString())')"
  body="{\"bookingId\":\"$booking_id\",\"userId\":\"smoke-user\",\"amountPaise\":45000,\"currency\":\"INR\",\"cardToken\":\"$card_token\",\"payBy\":\"$pay_by\"}"
  http POST "$PAYMENT_URL/internal/v1/payments" "$booking_token" "$body" -H "Idempotency-Key: booking:$booking_id:charge"
  assert_eq "POST /internal/v1/payments is 202" "202" "$HTTP_CODE"

  # Payment reaches the provider on its own (the worker ticks every second): wait for the definitive FAILED.
  pay_status() {
    http GET "$PAYMENT_URL/internal/v1/payments/by-booking/$booking_id" "$booking_token"
    [ "$HTTP_CODE" = 200 ] && printf '%s' "$HTTP_BODY" | jget status
  }
  status=""
  for _ in $(seq 1 60); do
    status="$(pay_status || true)"
    [ "$status" != FAILED ] || break
    sleep 1
  done
  assert_eq "the payment with the decline test card ends FAILED (Payment reached the provider)" "FAILED" "$status"
  # pay_status ran in a command substitution (a subshell), so read the payment again here to have HTTP_BODY in this shell
  pay_status > /dev/null || true
  assert_eq "... with failureCode DECLINED" "DECLINED" "$(printf '%s' "$HTTP_BODY" | jget failureCode)"

  # The Ledger posts a webhook to http://payment:8080/v1/provider/webhooks; DELIVERED means Payment answered 2xx,
  # i.e. the URL is reachable on provider-edge and the signature secret matches. The reference is the booking id.
  webhook_state() {
    compose "${PROFILES[@]}" exec -T -e PGPASSWORD="$LEDGER_DB_SUPERUSER_PASSWORD" ledger-postgres \
      psql -h 127.0.0.1 -U postgres -d ledger_db -tA -v ON_ERROR_STOP=1 \
      -c "SELECT status FROM webhook_event WHERE (body::jsonb #>> '{data,reference}') = '$booking_id' OR body LIKE '%$booking_id%' ORDER BY created_at DESC LIMIT 1" | tr -d '\r'
  }
  wstate=""
  for _ in $(seq 1 90); do
    wstate="$(webhook_state 2>/dev/null || true)"
    [ "$wstate" != DELIVERED ] || break
    sleep 1
  done
  assert_eq "the ledger webhook for this reference is DELIVERED (URL and signature secret match)" "DELIVERED" "$wstate"

  # This booking exists in no Booking database. Once Booking consumes payment.events, its handling of the events
  # of this payment lands on the dead-letter topic booking-service-payment.dlq. That is expected here, not a fault.
  echo "  note: bookingId $booking_id is unknown to Booking, so its payment events will end on booking-service-payment.dlq"
else
  echo "  SKIP provider round trip: the ledger profile is not up (run make up-ledger); not counted as a failure"
fi

finish
