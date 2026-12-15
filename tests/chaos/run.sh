#!/usr/bin/env bash
# Failure (chaos) test driver. Run through `make test-chaos`: it sets the project (sf-chaos*), the env file and
# the Compose override, and refuses anything that could be the developer's own stack.
#
#   CHAOS_PASSES=3 ONLY=redis|kafka|crash make test-chaos
#
# Per pass: a fresh stack (core + ledger, volumes wiped first), then the scenarios in order. After each scenario
# the stack is reconciled (seats, then money K1-K10) and the audit chains are verified, so a scenario passes only
# if its own claims (the Java test) AND the cross-system invariants hold. Prints a table; exit 1 on any failure.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT" || exit 2

case "${SEATFLOW_PROJECT:-}" in sf-chaos*) ;; *) echo "REFUSED: run make test-chaos (project '${SEATFLOW_PROJECT:-}')" >&2; exit 2 ;; esac
case "${SEATFLOW_ENV_FILE##*/}" in *chaos*.env) ;; *) echo "REFUSED: the env file must be named like *chaos*.env" >&2; exit 2 ;; esac
[ -n "${SEATFLOW_COMPOSE_OVERRIDE:-}" ] || { echo "REFUSED: no compose override" >&2; exit 2; }

if command -v cygpath >/dev/null 2>&1; then
  SEATFLOW_ENV_FILE="$(cygpath -m "$SEATFLOW_ENV_FILE")"
  SEATFLOW_COMPOSE_OVERRIDE="$(cygpath -m "$SEATFLOW_COMPOSE_OVERRIDE")"
fi
export SEATFLOW_PROJECT SEATFLOW_ENV_FILE SEATFLOW_COMPOSE_OVERRIDE

dc() {
  MSYS_NO_PATHCONV=1 docker compose -f "$ROOT/deploy/compose/docker-compose.yml" -f "$SEATFLOW_COMPOSE_OVERRIDE" \
    -p "$SEATFLOW_PROJECT" --env-file "$SEATFLOW_ENV_FILE" --profile core --profile ledger "$@"
}

PASSES="${CHAOS_PASSES:-1}"
ONLY="${ONLY:-}"
SCENARIOS=(redis kafka crash)
declare -A TESTS=([redis]=RedisChaosIT [kafka]=KafkaChaosIT [crash]=CrashChaosIT)

declare -a rows
rc=0
suite_start=$SECONDS

for pass in $(seq 1 "$PASSES"); do
  echo
  echo "######## pass $pass of $PASSES (project $SEATFLOW_PROJECT)"
  p0=$SECONDS
  dc down -v --remove-orphans >/dev/null 2>&1 || true
  echo "== bringing the stack up"
  if ! make --no-print-directory up-ledger >".tmp/chaos-up-$pass.log" 2>&1; then
    echo "FAIL: the stack did not come up (see .tmp/chaos-up-$pass.log)"; tail -30 ".tmp/chaos-up-$pass.log"; rows+=("pass $pass | stack up | FAIL | $((SECONDS - p0))s"); rc=1; continue
  fi
  echo "   stack up in $((SECONDS - p0))s"
  make --no-print-directory mail-guard || { rows+=("pass $pass | mail-guard | FAIL | 0s"); rc=1; continue; }

  for s in "${SCENARIOS[@]}"; do
    if [ -n "$ONLY" ] && [ "$ONLY" != "$s" ]; then continue; fi
    echo
    echo "== pass $pass: scenario $s (${TESTS[$s]})"
    t0=$SECONDS
    res=PASS; detail=""
    if ! mvn -B -q -Pchaos -pl tests/chaos verify "-Dit.test=${TESTS[$s]}" -Dfailsafe.failIfNoSpecifiedTests=false \
        >".tmp/chaos-$s-$pass.log" 2>&1; then
      res=FAIL; detail="claims"; rc=1
      echo "---- ${TESTS[$s]} failed; tail of .tmp/chaos-$s-$pass.log"; tail -60 ".tmp/chaos-$s-$pass.log"
    fi
    grep -E '^\[CHAOS\]' ".tmp/chaos-$s-$pass.log" || true
    t1=$SECONDS
    echo "-- cross-system checks after $s"
    if ! dc exec -T audit //audit -verify; then res=FAIL; detail="$detail audit-verify"; rc=1; fi
    if ! make --no-print-directory reconcile; then res=FAIL; detail="$detail reconcile"; rc=1; fi
    if ! make --no-print-directory reconcile MONEY=1; then res=FAIL; detail="$detail reconcile-money"; rc=1; fi
    rows+=("pass $pass | $s | $res | test $((t1 - t0))s, with checks $((SECONDS - t0))s | $detail")
  done
  echo "   pass $pass took $((SECONDS - p0))s"
done

echo
echo "== results (project $SEATFLOW_PROJECT)"
for r in "${rows[@]}"; do echo "$r"; done
echo "total $((SECONDS - suite_start))s"
if [ "$rc" -eq 0 ]; then echo "ALL PASSED"; else echo "FAILED"; fi
# The stack stays up for inspection until the next run wipes it; `docker compose -p sf-chaos down -v` removes it.
exit "$rc"
