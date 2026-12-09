#!/usr/bin/env bash
# 00: the failpoint exists only behind ledger.failpoints.enabled=true. A real ledger-service container
# started with a failpoint set and the switch off must refuse to start; one started with neither must
# come up (its health is the proof). The deployment's Compose files are checked for any failpoint
# setting by run.sh's preflight.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"

# A throw-away container of the service in this project, no published port, removed afterwards.
out="$(timeout 150 bash -c "$(declare -f dc guard_project to_native); T17_PROJECT='$T17_PROJECT' BASE_COMPOSE='$BASE_COMPOSE' OVERRIDE_COMPOSE='$OVERRIDE_COMPOSE' SCALED_COMPOSE='$SCALED_COMPOSE' T17_ENV_FILE='$T17_ENV_FILE' \
  dc run --rm --no-deps -T -e LEDGER_FAILPOINTS_ENABLED=false -e LEDGER_FAILPOINT=after-capture ledger-service" 2>&1)"
rc=$?
if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q 'ledger.failpoint is set but ledger.failpoints.enabled is not true'; then
  ok "00: a failpoint set while the switch is off stops the start (exit $rc)"
else
  bad "00: ledger-service started, or failed for another reason, with a failpoint and the switch off (exit $rc)"
fi
# An unknown name is refused too, even with the switch on.
out="$(timeout 150 bash -c "$(declare -f dc guard_project to_native); T17_PROJECT='$T17_PROJECT' BASE_COMPOSE='$BASE_COMPOSE' OVERRIDE_COMPOSE='$OVERRIDE_COMPOSE' SCALED_COMPOSE='$SCALED_COMPOSE' T17_ENV_FILE='$T17_ENV_FILE' \
  dc run --rm --no-deps -T -e LEDGER_FAILPOINTS_ENABLED=true -e LEDGER_FAILPOINT=not-a-point ledger-service" 2>&1)"
rc=$?
if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q 'not a known point'; then
  ok "00: an unknown failpoint name stops the start (exit $rc)"
else
  bad "00: an unknown failpoint name did not stop the start (exit $rc)"
fi
# And the stack's own ledger-service, started with the failpoint off, carries no armed point.
assert_eq "00: the running ledger-service is healthy with no point armed" 1 \
  "$(curl -sf --max-time 3 "$(ledger_url 1)/actuator/health" >/dev/null && echo 1 || echo 0)"
scenario_summary
