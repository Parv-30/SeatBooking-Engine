#!/usr/bin/env bash
# 04: the revenue account is frozen, so a captured payment cannot be posted and has to be voided; the
# ledger-service is killed right after the void call. After a restart without the failpoint the payment
# ends failed: one void at the card, no posting.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s04-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"
REVENUE=merchant-seatflow-revenue-INR
unfreeze() { ledger_sql "UPDATE accounts SET status='ACTIVE' WHERE account_ref='$REVENUE'" >/dev/null; }
trap unfreeze EXIT

ref="$(new_payment "$RUN" 1)" || { scenario_summary; exit 1; }
ledger_sql "UPDATE accounts SET status='FROZEN' WHERE account_ref='$REVENUE'" >/dev/null
ledger_with_failpoint after-void-call || { bad "could not start ledger-service with the failpoint"; scenario_summary; exit 1; }

r="$(api 1 POST /v1/payments "booking:$ref:charge" "$W/body-1.json")"
note "create answered: ${r%% *}"
wait_until 120 "the failpoint halted ledger-service in the void" halted
pid="$(payment_id_of "$ref")"
[ -n "$pid" ] || { bad "04: the payment was never stored"; scenario_summary; exit 1; }
assert_eq "04: the card network applied the void" 1 "$(card_successes "$pid:void")"
assert_eq "04: the capture had been applied (money was taken)" 1 "$(card_successes "$pid:capture")"
assert_eq "04: the payment was VOID_PENDING when the process died" VOID_PENDING "$(payment_status_of "$ref")"

note "restarting ledger-service without the failpoint (revenue stays frozen)"
ledger_with_failpoint "" || bad "could not restart ledger-service"
wait_until 180 "payment $ref failed after the restart" status_is "$ref" FAILED
assert_eq "04: failed" FAILED "$(payment_status_of "$ref")"
assert_eq "04: exactly one void at the card" 1 "$(card_successes "$pid:void")"
assert_eq "04: the void was not also refunded" 0 "$(sim_sql "SELECT count(*) FROM sim_operation WHERE scope LIKE '$pid:%refund%' AND status='SUCCEEDED'")"
assert_eq "04: no posting" 0 "$(charges_of "$pid")"
assert_eq "04: the failure is the ledger's" LEDGER_UNRECOVERABLE "$(ledger_sql "SELECT failure_code FROM provider_payment WHERE payment_id='$pid'")"
unfreeze

assert_invariants "04"
assert_card_and_ledger_agree "04"
assert_sink_matches_ledger "04"
scenario_summary
