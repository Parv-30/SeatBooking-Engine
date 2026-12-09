#!/usr/bin/env bash
# Runs the provider failure tests (RFC 0002 section 9, Task 17 gate) in a Compose project of their own.
#
#   bash services/ledger/failure/run.sh [--only 01,03] [--keep]
#
# Brings the ledger profile (ledger-postgres, gateway-simulator, ledger-service) plus a webhook sink up in
# project $T17_PROJECT (default t17fail; never "seatflow"), runs every scenario, prints a table and exits 1
# if any failed. The project and its volumes are removed at the end unless --keep.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
. "$here/lib.sh"

only=""; keep=0
while [ $# -gt 0 ]; do
  case "$1" in
    --only) only="$2"; shift ;;
    --keep) keep=1 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

SCENARIOS=(00-failpoint-guard 01-db-lost-during-posting 02-kill-after-capture 03-kill-during-refund 04-kill-during-void
           05-gateway-down-and-slow 06-webhook-sink-down 07-two-replicas 08-invariant-controls)

preflight() {
  local hits
  # The failpoint exists only behind the failure override: no deployment file may arm or enable it.
  hits="$(cd "$ROOT" && grep -rIil 'failpoint' deploy services/ledger/docker-compose.yml services/ledger/.env.example services/ledger/ledger-service/Dockerfile services/ledger/gateway-simulator/Dockerfile .github Makefile 2>/dev/null || true)"
  if [ -n "$hits" ]; then echo "FAIL: failpoint settings found in deployment files: $hits"; return 1; fi
  if ! guard_out="$(MSYS_NO_PATHCONV=1 docker compose -p "$T17_PROJECT" -f "$BASE_COMPOSE" --env-file "$(to_native "$T17_ENV_FILE")" \
        --profile ledger --profile core config 2>/dev/null)"; then
    echo "FAIL: the deployment compose file does not render"; return 1
  fi
  if printf '%s' "$guard_out" | grep -qi 'failpoint'; then echo "FAIL: the rendered deployment config contains a failpoint setting"; return 1; fi
  echo "preflight: no failpoint setting in the deployment's Compose files or in their rendered config"
}

cleanup() {
  if [ "$keep" -eq 0 ]; then
    dc down -v --remove-orphans >/dev/null 2>&1 || true
    # the generated secrets and the API header are not kept after a run
    rm -f "$T17_ENV_FILE" "$AUTH_HDR"
  fi
}
trap cleanup EXIT

ensure_env
started=$SECONDS
preflight || exit 1
# A clean start: nothing of an earlier run (data volumes included) may leak into this one.
dc down -v --remove-orphans >/dev/null 2>&1 || true
echo "== bringing the stack up (project $T17_PROJECT)"
if ! stack_up; then echo "FAIL: the stack did not come up"; exit 1; fi

declare -a names results times
rc=0
for s in "${SCENARIOS[@]}"; do
  id="${s%%-*}"
  if [ -n "$only" ] && [[ ",$only," != *",$id,"* ]]; then continue; fi
  echo
  echo "== $s"
  t0=$SECONDS
  if bash "$here/$s.sh"; then r=PASS; else r=FAIL; rc=1; fi
  names+=("$s"); results+=("$r"); times+=("$((SECONDS - t0))s")
done

echo
echo "== results (project $T17_PROJECT)"
for i in "${!names[@]}"; do printf '%-34s %-5s %s\n' "${names[$i]}" "${results[$i]}" "${times[$i]}"; done
echo "total $((SECONDS - started))s"
[ "$rc" -eq 0 ] && echo "ALL PASSED" || echo "FAILED"
exit "$rc"
