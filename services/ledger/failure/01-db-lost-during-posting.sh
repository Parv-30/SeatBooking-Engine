#!/usr/bin/env bash
# 01: the database goes away while 20 card payments are being created, and comes back after 10 s.
# End state: every payment is succeeded or failed (none lost, none stuck); a resend with the same key
# replays (never a second payment, never a second charge).
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
N=20
RUN="s01-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"

for i in $(seq 1 $N); do
  ref="$RUN-$i"
  tok="$(mint_token)"
  [ -n "$tok" ] || { bad "could not mint card token $i"; scenario_summary; exit 1; }
  payment_body "$ref" 45000 "$tok" > "$W/body-$i.json"
done
ok "minted $N card tokens"

# A capture that takes 600 ms and creates started 100 ms apart spread the 20 payments over every step
# (not started, authorizing, capturing, posting, done) when the database is stopped under them.
simulator_with SIM_SCENARIO_CAPTURE=SLOW:600 SIM_TIMEOUT_MS=4000 || { bad "could not start the simulator"; scenario_summary; exit 1; }
for i in $(seq 1 $N); do
  ( api 1 POST /v1/payments "booking:$RUN-$i:charge" "$W/body-$i.json" > "$W/first-$i.out" ) &
  [ "$i" -ne 10 ] || { note "stopping ledger-postgres (gateway-simulator uses it too)"; ( dc stop -t 1 ledger-postgres >/dev/null 2>&1 ) & }
  sleep 0.1
done
sleep 11
note "starting ledger-postgres"
dc start ledger-postgres >/dev/null
wait_until 90 "ledger-postgres accepts queries" ledger_sql "SELECT 1" || { scenario_summary; exit 1; }
wait   # the creates that were in flight
# The test means nothing if the database went away after everything was done: count what was interrupted.
clean=0
for i in $(seq 1 $N); do
  out="$(cat "$W/first-$i.out")"
  case "$out" in "201 "*'"status":"succeeded"'*) clean=$((clean + 1));; esac
done
note "first answers: $clean clean 201 succeeded, $((N - clean)) interrupted (no answer, error or not final)"
[ "$((N - clean))" -ge 1 ] && ok "01: the outage interrupted $((N - clean)) of $N creates" || bad "01: inconclusive, no create was interrupted"

# Resend every request with its own key until the payment is final. A request the ledger never
# saw is simply created now; one it saw is replayed.
final() { case "$1" in succeeded|failed) return 0;; *) return 1;; esac; }
deadline=$((SECONDS + 180))
declare -A status pid
pending=$N
while [ "$pending" -gt 0 ] && [ $SECONDS -lt $deadline ]; do
  pending=0
  for i in $(seq 1 $N); do
    if final "${status[$i]:-}"; then continue; fi
    r="$(api 1 POST /v1/payments "booking:$RUN-$i:charge" "$W/body-$i.json")"
    code="${r%% *}"; body="${r#* }"
    st="$(jget "$body" status)"
    if [ "$code" = 200 ] || [ "$code" = 201 ]; then status[$i]="$st"; pid[$i]="$(jget "$body" paymentId)"; fi
    final "${status[$i]:-}" || pending=$((pending + 1))
  done
  [ "$pending" -eq 0 ] || sleep 2
done

succ=0; fail=0; other=0
for i in $(seq 1 $N); do
  case "${status[$i]:-}" in succeeded) succ=$((succ + 1));; failed) fail=$((fail + 1));; *) other=$((other + 1));; esac
done
note "succeeded=$succ failed=$fail not-final=$other"
assert_eq "01: every payment ended succeeded or failed" 0 "$other"

# Replays: one more resend each; it must be a replay of the very payment that exists, and the database
# must hold exactly one payment per key.
mismatch=0
for i in $(seq 1 $N); do
  r="$(api 1 POST /v1/payments "booking:$RUN-$i:charge" "$W/body-$i.json")"
  code="${r%% *}"; body="${r#* }"
  [ "$code" = 200 ] && [ "$(jget "$body" paymentId)" = "${pid[$i]:-none}" ] && [ "$(jget "$body" status)" = "${status[$i]:-none}" ] || mismatch=$((mismatch + 1))
done
assert_eq "01: a resend with the same key replays the same payment" 0 "$mismatch"
assert_eq "01: one payment per key" "$N" "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%'")"
assert_eq "01: one CHARGE per succeeded payment" "$succ" "$(ledger_sql "SELECT count(*) FROM provider_payment p JOIN transactions t ON t.idempotency_key='pay:'||p.payment_id WHERE p.reference LIKE '$RUN-%' AND t.transaction_type='CHARGE'")"

simulator_with SIM_SCENARIO_CAPTURE= SIM_TIMEOUT_MS=4000 >/dev/null || true
assert_invariants "01"
assert_card_and_ledger_agree "01"
assert_sink_matches_ledger "01"
scenario_summary
