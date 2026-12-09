#!/usr/bin/env bash
# 06: the merchant's webhook receiver is down for 2 minutes while 10 payments succeed. Every webhook is
# delivered (at least once, with a valid signature) after it comes back.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s06-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"
N=10
for i in $(seq 1 $N); do new_payment "$RUN" "$i" >/dev/null || { scenario_summary; exit 1; }; done

dc stop webhook-sink >/dev/null
t0=$SECONDS
for i in $(seq 1 $N); do ( api 1 POST /v1/payments "booking:$RUN-$i:charge" "$W/body-$i.json" > "$W/out-$i" ) & done
wait
wait_until 90 "all $N payments succeeded" test "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%' AND status='SUCCEEDED'")" = "$N"
assert_eq "06: $N payments succeeded while the receiver is down" "$N" "$(ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$RUN-%' AND status='SUCCEEDED'")"
assert_eq "06: their $N webhooks are owed" "$N" "$(ledger_sql "SELECT count(*) FROM webhook_event WHERE status='PENDING' AND body::jsonb->'data'->>'reference' LIKE '$RUN-%'")"

while [ $((SECONDS - t0)) -lt 120 ]; do sleep 2; done
assert_eq "06: after 2 minutes none is delivered" 0 "$(ledger_sql "SELECT count(*) FROM webhook_event WHERE status='DELIVERED' AND body::jsonb->'data'->>'reference' LIKE '$RUN-%'")"
assert_eq "06: none is dead" 0 "$(ledger_sql "SELECT count(*) FROM webhook_event WHERE status='DEAD'")"
note "the receiver is back after $((SECONDS - t0)) s"
dc start webhook-sink >/dev/null
wait_until 60 "the sink answers" curl -sf "$SINK_URL/healthz"

# Back-off is capped at 5 minutes, so the wait is bounded by that plus the delivery tick.
WEBHOOK_DRAIN_SECONDS=420
wait_until "$WEBHOOK_DRAIN_SECONDS" "every webhook delivered" webhooks_drained
delivered="$(ledger_sql "SELECT count(*) FROM webhook_event WHERE status='DELIVERED' AND body::jsonb->'data'->>'reference' LIKE '$RUN-%'")"
assert_eq "06: all $N delivered after the restart" "$N" "$delivered"
# At the sink: one verified payment.succeeded per payment.
missing=0
for id in $(ledger_sql "SELECT payment_id FROM provider_payment WHERE reference LIKE '$RUN-%'"); do
  n="$(sink_json | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{const r=JSON.parse(s);console.log(r.filter(x=>x.verified&&x.type==="payment.succeeded"&&x.objectId===process.argv[1]).length)})' "$id")"
  [ "${n:-0}" -ge 1 ] || missing=$((missing + 1))
done
assert_eq "06: the sink holds a verified payment.succeeded for every payment" 0 "$missing"

assert_invariants "06"
assert_card_and_ledger_agree "06"
assert_sink_matches_ledger "06"
scenario_summary
