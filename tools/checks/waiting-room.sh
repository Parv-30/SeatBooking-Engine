#!/usr/bin/env bash
# Waiting Room smoke check, including the cross-service contract: the admission token
# issued here must be accepted by the Seat Service on a hot show, and revoking the
# lease must make Seat reject it.
. "$(dirname "$0")/../lib.sh"
echo "waiting-room:"

hold_body() { printf '{"seatIds":["%s"],"showVersion":1}' "$1"; }

http GET "$WAITING_ROOM_URL/readyz"
assert_eq "/readyz is 200" "200" "$HTTP_CODE"

SHOW="$(uuid)"
if compose exec -T -e SEAT_DEV_SEED=1 seat /seat-cli seed-show --show "$SHOW" --seats 40 --hot >/dev/null 2>&1; then
  ok "seeded hot show"
else
  bad "could not seed hot show (is the seat container running?)"; finish; exit 1
fi

c1="$(kc_user_token customer1)"
svc="$(kc_svc_token)"
booking_svc="$(kc_booking_token)"
c1_id="$(jwt_claim "$c1" sub)"

http POST "$WAITING_ROOM_URL/v1/shows/$SHOW/queue" ""
assert_eq "unauthenticated join is 401" "401" "$HTTP_CODE"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)"
assert_eq "hold on a hot show without admission is 403" "403" "$HTTP_CODE"
assert_eq "error code is ADMISSION_REQUIRED" "ADMISSION_REQUIRED" "$(printf '%s' "$HTTP_BODY" | jget code)"

http POST "$WAITING_ROOM_URL/v1/shows/$SHOW/queue" "$c1"
assert_eq "join is 200" "200" "$HTTP_CODE"
pos="$(printf '%s' "$HTTP_BODY" | jget position)"
adm="$(printf '%s' "$HTTP_BODY" | jget admitted)"
# The scheduler may admit within the same tick as the join, so both outcomes are valid.
# Never print the body: an admitted reply carries a live admissionToken.
if [ "${pos:-0}" -ge 1 ] 2>/dev/null || [ "$adm" = "true" ]; then ok "join reports a queue position or an immediate admission"; else bad "join reported neither a position nor admission (HTTP $HTTP_CODE)"; fi

token=""
for _ in $(seq 1 20); do
  http GET "$WAITING_ROOM_URL/v1/shows/$SHOW/queue/me" "$c1"
  if [ "$(printf '%s' "$HTTP_BODY" | jget admitted)" = "true" ]; then token="$(printf '%s' "$HTTP_BODY" | jget admissionToken)"; break; fi
  sleep 1
done
[ -n "$token" ] && ok "admitted after the rate window" || { bad "never admitted within 20s"; finish; exit 1; }

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "$(hold_body A1)" -H "Idempotency-Key: $(uuid)" -H "X-Admission-Token: $token"
assert_eq "Seat accepts the Waiting Room admission token (201)" "201" "$HTTP_CODE"
hold_id="$(printf '%s' "$HTTP_BODY" | jget holdId)"

http DELETE "$SEAT_URL/v1/shows/$SHOW/holds/$hold_id" "$c1"
assert_eq "hold released (204)" "204" "$HTTP_CODE"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "$(hold_body A2)" -H "Idempotency-Key: $(uuid)" -H "X-Admission-Token: $token"
assert_eq "the lease is reusable, not single-use (201)" "201" "$HTTP_CODE"
hold_id="$(printf '%s' "$HTTP_BODY" | jget holdId)"
http DELETE "$SEAT_URL/v1/shows/$SHOW/holds/$hold_id" "$c1"

http DELETE "$WAITING_ROOM_URL/internal/v1/shows/$SHOW/leases/$c1_id" "$c1"
assert_eq "customer token cannot revoke a lease (403)" "403" "$HTTP_CODE"
http DELETE "$WAITING_ROOM_URL/internal/v1/shows/$SHOW/leases/$c1_id" "$svc"
assert_eq "another service client cannot revoke a lease (403)" "403" "$HTTP_CODE"
http DELETE "$WAITING_ROOM_URL/internal/v1/shows/$SHOW/leases/$c1_id" "$booking_svc"
assert_eq "service revokes the lease (200)" "200" "$HTTP_CODE"

http POST "$SEAT_URL/v1/shows/$SHOW/holds" "$c1" "$(hold_body A3)" -H "Idempotency-Key: $(uuid)" -H "X-Admission-Token: $token"
assert_eq "Seat rejects a revoked admission token (403)" "403" "$HTTP_CODE"
assert_eq "revoked token error code is ADMISSION_INVALID" "ADMISSION_INVALID" "$(printf '%s' "$HTTP_BODY" | jget code)"

finish
