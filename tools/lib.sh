#!/usr/bin/env bash
# Shared helpers for tools/checks/*.sh and tools/keycloak/*.sh. Source this file.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT/deploy/compose/docker-compose.yml"
ENV_FILE="$ROOT/deploy/compose/.env"
[ -f "$ENV_FILE" ] || ENV_FILE="$ROOT/deploy/compose/.env.example"
set -a
# shellcheck disable=SC1090
. "$ENV_FILE"
set +a

compose() { docker compose -f "$COMPOSE_FILE" "$@"; }

PASS=0
FAIL=0
ok()  { echo "  ok   $1"; PASS=$((PASS + 1)); }
bad() { echo "  FAIL $1"; FAIL=$((FAIL + 1)); }

# assert_eq <name> <expected> <actual>
assert_eq() {
  if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (expected '$2', got '$3')"; fi
}
# assert_succeeds <name> <command...>
assert_succeeds() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then ok "$name"; else bad "$name (command failed)"; fi
}
# assert_fails <name> <command...>
assert_fails() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then bad "$name (command succeeded but must fail)"; else ok "$name"; fi
}
# assert_fails_with <name> <expected-substring> <command...>
# Like assert_fails, but the failure must also mention <expected-substring> in its
# stdout/stderr, so an unrelated failure (bad password, container down) cannot pass.
assert_fails_with() {
  local name="$1" want="$2" out; shift 2
  if out="$("$@" 2>&1)"; then
    bad "$name (command succeeded but must fail)"
  elif [[ "$out" == *"$want"* ]]; then
    ok "$name"
  else
    bad "$name (failed, but output did not contain '$want': $(echo "$out" | head -n 1))"
  fi
}
finish() {
  echo "  -> $PASS passed, $FAIL failed"
  [ "$FAIL" -eq 0 ]
}
