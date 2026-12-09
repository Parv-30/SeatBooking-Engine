#!/usr/bin/env bash
# 03: the ledger-service is killed right after the card network refunded, before that was recorded.
# After a restart without the failpoint the refund ends succeeded: one card refund, one REFUND posting.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s03-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"

ref="$(make_succeeded_payment "$RUN" 1)" || { scenario_summary; exit 1; }
pid="$(payment_id_of "$ref")"
rref="refund:$ref"
printf '{"reference":"%s","amountMinor":33750,"metadata":{"bookingId":"%s"}}' "$rref" "$ref" > "$W/refund.json"

ledger_with_failpoint after-card-refund || { bad "could not start ledger-service with the failpoint"; scenario_summary; exit 1; }
r="$(api 1 POST "/v1/payments/$pid/refunds" "$rref" "$W/refund.json")"
note "refund create answered: ${r%% *} (the process died inside the request)"
wait_until 60 "the failpoint halted ledger-service" halted
rid="$(refund_id_of "$rref")"
[ -n "$rid" ] || { bad "03: the refund was never stored"; scenario_summary; exit 1; }
assert_eq "03: the card network applied the refund" 1 "$(card_successes "$rid:refund")"
assert_eq "03: but the ledger had not recorded it" PROCESSING "$(refund_status_of "$rref")"
assert_eq "03: no REFUND posting yet" 0 "$(refund_postings_of "$rid")"

note "restarting ledger-service without the failpoint"
ledger_with_failpoint "" || bad "could not restart ledger-service"
wait_until 180 "refund $rref succeeded after the restart" refund_is "$rref" SUCCEEDED
assert_eq "03: succeeded" SUCCEEDED "$(refund_status_of "$rref")"
assert_eq "03: exactly one refund at the card" 1 "$(card_successes "$rid:refund")"
assert_eq "03: exactly one REFUND posting" 1 "$(refund_postings_of "$rid")"
assert_eq "03: the payment shows the refunded amount" 33750 "$(ledger_sql "SELECT refunded_minor FROM provider_payment WHERE payment_id='$pid'")"
assert_eq "03: nothing is left reserved" 0 "$(ledger_sql "SELECT refund_reserved_minor FROM provider_payment WHERE payment_id='$pid'")"
assert_eq "03: a replay of the create says succeeded" succeeded "$(jget "$(r="$(api 1 POST "/v1/payments/$pid/refunds" "$rref" "$W/refund.json")"; echo "${r#* }")" status)"

assert_invariants "03"
assert_card_and_ledger_agree "03"
assert_sink_matches_ledger "03"
scenario_summary
