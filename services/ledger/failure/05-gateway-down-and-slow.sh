#!/usr/bin/env bash
# 05: the card gateway is down, then every operation (authorize, capture, refund, void) gets a timeout
# that was applied or one that was not (TIMEOUT_APPLIED / TIMEOUT_NOT_APPLIED), and a slow capture
# (2 s: slow but inside ledger-service's 3 s read timeout. SLOW beyond it makes EVERY call of that
# operation, replays included, time out, which is an outage, not a slow call).
# End state: no card operation ever happens twice; `resolve` finishes the payments whose operation was
# never applied; the rest finish on their own through the retries (same key, so the same answer).
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s05-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"
REVENUE=merchant-seatflow-revenue-INR
freeze()   { ledger_sql "UPDATE accounts SET status='FROZEN' WHERE account_ref='$REVENUE'" >/dev/null; }
unfreeze() { ledger_sql "UPDATE accounts SET status='ACTIVE' WHERE account_ref='$REVENUE'" >/dev/null; }
trap unfreeze EXIT

# Every stall is longer than ledger-service's 3 s read timeout, so a "timeout" is one for the client.
sim_with() { simulator_with SIM_TIMEOUT_MS=4000 "$@"; }
sim_clean() { sim_with SIM_SCENARIO_AUTHORIZE= SIM_SCENARIO_CAPTURE= SIM_SCENARIO_VOID= SIM_SCENARIO_REFUND=; }
create() { api 1 POST /v1/payments "booking:$1:charge" "$W/body-$2.json"; }
refund_body() { printf '{"reference":"refund:%s","amountMinor":%s,"metadata":{"bookingId":"%s"}}' "$1" "$2" "$1" > "$W/refund-$1.json"; }
create_refund() { refund_body "$1" "${2:-33750}"; api 1 POST "/v1/payments/$(payment_id_of "$1")/refunds" "refund:$1" "$W/refund-$1.json"; }
card_ops() { # <scope-prefix> <op...>: the successes of each operation, as "op=n"
  local p="$1" out="" op; shift
  for op in "$@"; do out="$out $op=$(card_successes "$p:$op")"; done
  echo "${out# }"
}

sim_clean || { bad "could not start the simulator"; scenario_summary; exit 1; }
# Everything that needs a clean gateway first: tokens, and the two payments the refund cases will use.
declare -A REF
for k in down a b c na-auth na-cap voidcase; do REF[$k]="$(new_payment "$RUN" "$k")" || { scenario_summary; exit 1; }; done
for k in r1 r2; do REF[$k]="$(make_succeeded_payment "$RUN" "$k")" || { scenario_summary; exit 1; }; done

# ---- A: the gateway is stopped while a payment is created ----
echo "-- A: gateway down"
ref="${REF[down]}"
dc stop gateway-simulator >/dev/null
r="$(create "$ref" down)"
assert_eq "05A: create with the gateway down answers 201 processing" "201 processing" "${r%% *} $(jget "${r#* }" status)"
sleep 6
assert_eq "05A: still processing while the gateway is down" PROCESSING "$(payment_status_of "$ref")"
sim_clean || bad "could not restart the simulator"
wait_until 150 "payment $ref succeeded once the gateway is back" status_is "$ref" SUCCEEDED
pid="$(payment_id_of "$ref")"
assert_eq "05A: one authorize, one capture, one CHARGE" "authorize=1 capture=1 1" "$(card_ops "$pid" authorize capture) $(charges_of "$pid")"

# ---- B: timeouts that WERE applied, and a slow capture, on every operation at once ----
echo "-- B: TIMEOUT_APPLIED on authorize, refund and void; SLOW:2000 on capture"
sim_with SIM_SCENARIO_AUTHORIZE=TIMEOUT_APPLIED SIM_SCENARIO_CAPTURE=SLOW:2000 SIM_SCENARIO_REFUND=TIMEOUT_APPLIED SIM_SCENARIO_VOID=TIMEOUT_APPLIED \
  || bad "could not start the simulator"
ref="${REF[a]}"
create "$ref" a >/dev/null
wait_until 180 "payment $ref succeeded" status_is "$ref" SUCCEEDED
pid="$(payment_id_of "$ref")"
assert_eq "05B: authorize timed out (applied), capture slow: one of each, one CHARGE" "authorize=1 capture=1 1" "$(card_ops "$pid" authorize capture) $(charges_of "$pid")"

ref="${REF[r1]}"
create_refund "$ref" >/dev/null
wait_until 180 "refund of $ref succeeded" refund_is "refund:$ref" SUCCEEDED
rid="$(refund_id_of "refund:$ref")"
assert_eq "05B: refund timed out (applied): one card refund, one REFUND posting" "1 1" "$(card_successes "$rid:refund") $(refund_postings_of "$rid")"

ref="${REF[b]}"
freeze
create "$ref" b >/dev/null
# The revenue account stays frozen until the payment has ended: it is the posting that must fail.
wait_until 240 "payment $ref failed" status_is "$ref" FAILED
unfreeze
pid="$(payment_id_of "$ref")"
assert_eq "05B: void timed out (applied): one void, the capture happened once, no posting" "capture=1 void=1 0" "$(card_ops "$pid" capture void) $(charges_of "$pid")"

# ---- C: authorize never applied: resolve rules it out ----
echo "-- C: TIMEOUT_NOT_APPLIED on authorize"
sim_with SIM_SCENARIO_AUTHORIZE=TIMEOUT_NOT_APPLIED SIM_SCENARIO_CAPTURE= SIM_SCENARIO_REFUND= SIM_SCENARIO_VOID= || bad "could not start the simulator"
ref="${REF[na-auth]}"
create "$ref" na-auth >/dev/null
sleep 8
assert_eq "05C: stays processing while the authorize cannot be answered" PROCESSING "$(payment_status_of "$ref")"
api 1 POST "/v1/payments/by-reference/$ref/resolve" "resolve:$ref" >/dev/null
wait_until 60 "payment $ref failed after resolve" status_is "$ref" FAILED
pid="$(payment_id_of "$ref")"
assert_eq "05C: resolve ended it: no authorize, no capture, no posting" "authorize=0 capture=0 0" "$(card_ops "$pid" authorize capture) $(charges_of "$pid")"

# ---- D: capture never applied: resolve rules it out and the authorization is voided ----
echo "-- D: TIMEOUT_NOT_APPLIED on capture"
sim_with SIM_SCENARIO_AUTHORIZE= SIM_SCENARIO_CAPTURE=TIMEOUT_NOT_APPLIED SIM_SCENARIO_REFUND= SIM_SCENARIO_VOID= || bad "could not start the simulator"
ref="${REF[na-cap]}"
create "$ref" na-cap >/dev/null
sleep 8
assert_eq "05D: stays processing while the capture cannot be answered" PROCESSING "$(payment_status_of "$ref")"
api 1 POST "/v1/payments/by-reference/$ref/resolve" "resolve:$ref" >/dev/null
wait_until 60 "payment $ref failed after resolve" status_is "$ref" FAILED
pid="$(payment_id_of "$ref")"
wait_until 120 "the authorization of $ref released" test "$(card_successes "$pid:void")" = 1
assert_eq "05D: authorized once, never captured, voided once, no posting" "authorize=1 capture=0 void=1 0" "$(card_ops "$pid" authorize capture void) $(charges_of "$pid")"

# ---- E: refund and void never applied: they keep retrying under the same key, and finish once the gateway can ----
echo "-- E: TIMEOUT_NOT_APPLIED on refund and void"
sim_with SIM_SCENARIO_AUTHORIZE= SIM_SCENARIO_CAPTURE= SIM_SCENARIO_REFUND=TIMEOUT_NOT_APPLIED SIM_SCENARIO_VOID=TIMEOUT_NOT_APPLIED \
  || bad "could not start the simulator"
rref="${REF[r2]}"
create_refund "$rref" >/dev/null
ref="${REF[voidcase]}"
freeze
create "$ref" voidcase >/dev/null
wait_until 60 "payment $ref is VOID_PENDING" status_is "$ref" VOID_PENDING || true
unfreeze   # the void needs no ledger account; the refund's posting does
sleep 10
rid="$(refund_id_of "refund:$rref")"; pid="$(payment_id_of "$ref")"
assert_eq "05E: refund still processing, nothing refunded at the card" "PROCESSING 0" "$(refund_status_of "refund:$rref") $(card_successes "$rid:refund")"
assert_eq "05E: void still pending, nothing voided at the card" "VOID_PENDING 0" "$(payment_status_of "$ref") $(card_successes "$pid:void")"
sim_clean || bad "could not restart the simulator"
wait_until 300 "refund refund:$rref succeeded" refund_is "refund:$rref" SUCCEEDED
wait_until 300 "payment $ref failed" status_is "$ref" FAILED
assert_eq "05E: one card refund, one REFUND posting" "1 1" "$(card_successes "$rid:refund") $(refund_postings_of "$rid")"
assert_eq "05E: one void, no posting" "1 0" "$(card_successes "$pid:void") $(charges_of "$pid")"

sim_clean >/dev/null || true
assert_invariants "05"
assert_card_and_ledger_agree "05"
assert_sink_matches_ledger "05"
scenario_summary
