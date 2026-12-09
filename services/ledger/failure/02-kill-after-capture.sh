#!/usr/bin/env bash
# 02: the ledger-service is killed (exit 137) right after the card network captured, before the capture
# was recorded. After a restart without the failpoint the payment ends succeeded: one capture at the
# card, one CHARGE in the ledger.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"
RUN="s02-$(date +%s)"
W="$T17_WORK/$RUN"; mkdir -p "$W"

ref="$(new_payment "$RUN" 1)" || { scenario_summary; exit 1; }
ledger_with_failpoint after-capture || { bad "could not start ledger-service with the failpoint"; scenario_summary; exit 1; }

r="$(api 1 POST /v1/payments "booking:$ref:charge" "$W/body-1.json")"
note "create answered: ${r%% *} (the process died inside the request)"
wait_until 60 "the failpoint halted ledger-service" halted
pid="$(payment_id_of "$ref")"
[ -n "$pid" ] || { bad "02: the payment was never stored"; scenario_summary; exit 1; }

assert_eq "02: the card network applied the capture" 1 "$(card_successes "$pid:capture")"
assert_eq "02: but the ledger had not recorded it (the crash window)" PROCESSING "$(payment_status_of "$ref")"
assert_eq "02: nothing was posted yet" 0 "$(charges_of "$pid")"

note "restarting ledger-service without the failpoint"
ledger_with_failpoint "" || bad "could not restart ledger-service"
wait_until 120 "payment $ref succeeded after the restart" status_is "$ref" SUCCEEDED
assert_eq "02: succeeded" SUCCEEDED "$(payment_status_of "$ref")"
assert_eq "02: exactly one capture at the card" 1 "$(card_successes "$pid:capture")"
assert_eq "02: exactly one authorize at the card" 1 "$(card_successes "$pid:authorize")"
assert_eq "02: exactly one CHARGE" 1 "$(charges_of "$pid")"
assert_eq "02: a replay of the create says succeeded" succeeded "$(jget "$(r="$(api 1 POST /v1/payments "booking:$ref:charge" "$W/body-1.json")"; echo "${r#* }")" status)"

assert_invariants "02"
assert_card_and_ledger_agree "02"
assert_sink_matches_ledger "02"
scenario_summary
