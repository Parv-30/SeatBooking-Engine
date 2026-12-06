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

# MSYS_NO_PATHCONV: Git Bash on Windows would rewrite container paths such as /seat-cli into host paths
compose() { MSYS_NO_PATHCONV=1 docker compose -f "$COMPOSE_FILE" "$@"; }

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

# ---- HTTP / JSON / Keycloak helpers for the service smoke checks ----
# node does the JSON and JWT decoding so the checks need no jq. Tokens are passed
# only through variables and curl headers; they are never echoed.
js() { node -e "$@"; }

KC_BASE="http://localhost:${KEYCLOAK_HOST_PORT:-8080}"
SEAT_URL="http://127.0.0.1:${SEAT_HOST_PORT:-8090}"
WAITING_ROOM_URL="http://127.0.0.1:${WAITING_ROOM_HOST_PORT:-8091}"

# jget <dot.path>: reads JSON on stdin, prints the value (arrays/objects as JSON, missing as empty)
jget() {
  js 'let o; try { o = JSON.parse(require("fs").readFileSync(0,"utf8")); } catch (e) { process.exit(0); }
      const v = process.argv[1].split(".").reduce((a,k)=>a==null?a:a[k], o);
      if (v != null) process.stdout.write(typeof v === "object" ? JSON.stringify(v) : String(v));' "$1"
}

# jwt_claim <jwt> <dot.path>
jwt_claim() {
  printf '%s' "$1" | js '
    const t = require("fs").readFileSync(0,"utf8").trim().split(".")[1];
    const c = JSON.parse(Buffer.from(t,"base64url").toString());
    const v = process.argv[1].split(".").reduce((o,k)=>o==null?o:o[k], c);
    process.stdout.write(Array.isArray(v) ? v.join(",") : String(v));' "$2"
}

uuid() { js 'process.stdout.write(require("crypto").randomUUID())'; }

# kc_user_token <username>: password grant on the dev-only client
kc_user_token() {
  curl -fsS -X POST "$KC_BASE/realms/seatflow/protocol/openid-connect/token" \
    -d grant_type=password -d client_id=seatflow-dev-cli -d username="$1" -d password="$DEV_USER_PASSWORD" \
    | jget access_token
}

# kc_svc_token: client-credentials token of seatflow-svc (role service)
kc_svc_token() {
  curl -fsS -X POST "$KC_BASE/realms/seatflow/protocol/openid-connect/token" \
    -d grant_type=client_credentials -d client_id=seatflow-svc \
    --data-urlencode "client_secret=$SVC_CLIENT_SECRET" | jget access_token
}

# http <METHOD> <URL> [token] [json-body] [extra curl args...]
# Sets HTTP_CODE ("000" when unreachable) and HTTP_BODY.
HTTP_CODE=""
HTTP_BODY=""
http() {
  local method="$1" url="$2" token="${3:-}" body="${4:-}" out
  shift 4 2>/dev/null || shift $#
  local args=(-sS -m 15 -X "$method" -w $'\n%{http_code}')
  [ -z "$token" ] || args+=(-H "Authorization: Bearer $token")
  [ -z "$body" ] || args+=(-H "Content-Type: application/json" --data "$body")
  out="$(curl "${args[@]}" "$@" "$url" 2>/dev/null)" || out=$'\n000'
  HTTP_CODE="${out##*$'\n'}"
  HTTP_BODY="${out%$'\n'*}"
}

# wait_for <seconds> <command...>: retries once a second until the command succeeds
wait_for() {
  local n="$1"; shift
  while [ "$n" -gt 0 ]; do
    "$@" >/dev/null 2>&1 && return 0
    sleep 1; n=$((n - 1))
  done
  return 1
}
