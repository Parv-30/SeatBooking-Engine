#!/usr/bin/env bash
# 07: two ledger-service replicas share the database. 200 mixed operations (140 payments, 60 refunds)
# are spread over both; some payments are sent to both replicas at the same moment under one key; one
# replica is killed (SIGKILL) midway. End state: the invariants hold, every payment and refund is
# final, and every webhook was delivered.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s07-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"
BASE=60; NEW=140; PAR=24

export T17_SCALED=1   # the compose range of host ports instead of the fixed one
( dc up -d --no-deps --force-recreate --scale ledger-service=2 --wait --wait-timeout 240 ledger-service ) >/dev/null 2>&1
discover_scaled_ports
alive() { curl -sf --max-time 3 "$(ledger_url "$1")/actuator/health" >/dev/null; }
alive 1 && alive 2 && ok "07: both replicas are up" || { bad "07: two replicas did not come up"; scenario_summary; exit 1; }

# Tokens first (the load itself must not wait for them).
for i in $(seq 1 $((BASE + NEW))); do
  new_payment "$RUN" "$i" >/dev/null || { scenario_summary; exit 1; }
done
ok "minted $((BASE + NEW)) card tokens"

# send <n> <idempotency-key> <path> <file> : to replica 1 or 2 by n; if it does not answer, to the other one, same key
send() {
  local n="$1" key="$2" path="$3" file="$4" r first
  first=$(( n % 2 + 1 ))
  for attempt in 1 2 3 4; do
    r="$(api "$first" POST "$path" "$key" "$file")"
    case "${r%% *}" in 200|201) return 0;; esac
    echo "$n $attempt ${r%% *}" >> "$W/fallbacks"   # this request went to the other replica
    first=$(( 3 - first ))
    sleep 0.3
  done
  return 1
}
pay_job() {
  local i="$1" ref="$RUN-$1"
  if [ $((i % 10)) -eq 0 ]; then
    # the same request to both replicas at the same moment
    ( api 1 POST /v1/payments "booking:$ref:charge" "$W/body-$i.json" >/dev/null ) &
    ( api 2 POST /v1/payments "booking:$ref:charge" "$W/body-$i.json" >/dev/null ) &
    wait
  fi
  send "$i" "booking:$ref:charge" /v1/payments "$W/body-$i.json"
}
refund_job() {
  local i="$1" ref="$RUN-$1"
  printf '{"reference":"refund:%s","amountMinor":33750,"metadata":{"bookingId":"%s"}}' "$ref" "$ref" > "$W/refund-$i.json"
  send "$i" "refund:$ref" "/v1/payments/$(payment_id_of "$ref")/refunds" "$W/refund-$i.json"
}

# Phase 1: the base payments (their refunds come later).
for i in $(seq 1 $BASE); do pay_job "$i" & [ $((i % PAR)) -ne 0 ] || wait -n; done
wait
wait_until 180 "the $BASE base payments are succeeded" test "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%' AND status='SUCCEEDED'")" = "$BASE"

# Phase 2: 140 new payments and 60 refunds of the base payments, mixed; replica 1 is killed at operation 100.
ops=()
for i in $(seq $((BASE + 1)) $((BASE + NEW))); do ops+=("p$i"); done
for i in $(seq 1 $BASE); do ops+=("r$i"); done
# a deterministic shuffle
ops=($(printf '%s\n' "${ops[@]}" | awk 'BEGIN{srand(7)}{print rand() "\t" $0}' | sort -n | cut -f2))
k=0; killed=0; running=0
for op in "${ops[@]}"; do
  case "$op" in p*) pay_job "${op#p}" &;; r*) refund_job "${op#r}" &;; esac
  k=$((k + 1))
  if [ "$k" -eq 100 ]; then
    sleep 0.2
    if kill_replica 1; then killed=1; note "killed ledger-service replica 1 (SIGKILL) at operation $k"; fi
  fi
  running=$((running + 1))
  if [ "$running" -ge "$PAR" ]; then wait -n; running=$((running - 1)); fi
done
wait
assert_eq "07: a replica was killed midway" 1 "$killed"
fallbacks=0; [ ! -f "$W/fallbacks" ] || fallbacks="$(wc -l < "$W/fallbacks" | tr -d ' ')"
note "$fallbacks requests found their replica dead and went to the other one with the same key"
[ "$fallbacks" -ge 1 ] && ok "07: the kill was felt by clients" || bad "07: inconclusive, no request noticed the kill"

# Phase 3: resend everything to the replica that is still alive (a request the dead replica never
# stored is created now; one it stored is replayed), then wait for the sweeps to finish what was cut off.
survivor=2; alive 2 || survivor=1
note "resending all 200 operations to replica $survivor"
resend() {
  local op="$1" i
  i="${op#?}"
  case "$op" in
    p*) api "$survivor" POST /v1/payments "booking:$RUN-$i:charge" "$W/body-$i.json" >/dev/null ;;
    r*) api "$survivor" POST "/v1/payments/$(payment_id_of "$RUN-$i")/refunds" "refund:$RUN-$i" "$W/refund-$i.json" >/dev/null ;;
  esac
}
running=0
for op in "${ops[@]}"; do
  resend "$op" &
  running=$((running + 1)); [ "$running" -lt "$PAR" ] || { wait -n; running=$((running - 1)); }
done
wait

open_work() { ledger_sql "SELECT (SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%' AND status NOT IN ('SUCCEEDED','FAILED')) + (SELECT count(*) FROM provider_refund WHERE reference LIKE 'refund:$RUN-%' AND status NOT IN ('SUCCEEDED','FAILED'))"; }
wait_until 300 "no payment or refund of the run is still open" test "$(open_work)" = 0
assert_eq "07: no payment or refund left open" 0 "$(open_work)"

total=$((BASE + NEW))
assert_eq "07: one payment per key" "$total" "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%'")"
assert_eq "07: every payment succeeded" "$total" "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%' AND status='SUCCEEDED'")"
assert_eq "07: one refund per key" "$BASE" "$(ledger_sql "SELECT count(*) FROM provider_refund WHERE reference LIKE 'refund:$RUN-%'")"
assert_eq "07: every refund succeeded" "$BASE" "$(ledger_sql "SELECT count(*) FROM provider_refund WHERE reference LIKE 'refund:$RUN-%' AND status='SUCCEEDED'")"
assert_eq "07: refunded amounts add up" "$((BASE * 33750))" "$(ledger_sql "SELECT coalesce(sum(refunded_minor),0) FROM provider_payment WHERE reference LIKE '$RUN-%'")"
assert_eq "07: nothing stays reserved" 0 "$(ledger_sql "SELECT coalesce(sum(refund_reserved_minor),0) FROM provider_payment WHERE reference LIKE '$RUN-%'")"
assert_eq "07: each payment has exactly one succeeded webhook" 0 "$(ledger_sql "SELECT count(*) FROM (SELECT body::jsonb->'data'->>'objectId' o, type FROM webhook_event WHERE type LIKE '%.succeeded' GROUP BY 1,2 HAVING count(*) > 1) x")"
assert_eq "07: a succeeded webhook for every payment and refund" "$((total + BASE))" "$(ledger_sql "SELECT count(*) FROM webhook_event WHERE type LIKE '%.succeeded' AND (body::jsonb->'data'->>'reference' LIKE '$RUN-%' OR body::jsonb->'data'->>'reference' LIKE 'refund:$RUN-%')")"

assert_invariants "07"
assert_card_and_ledger_agree "07"
assert_sink_matches_ledger "07"
# back to one replica on the fixed port
unset T17_SCALED
( dc up -d --no-deps --force-recreate --scale ledger-service=1 ledger-service ) >/dev/null 2>&1 || true
scenario_summary
