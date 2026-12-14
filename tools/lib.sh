#!/usr/bin/env bash
# Shared helpers for tools/checks/*.sh and tools/keycloak/*.sh. Source this file.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT/deploy/compose/docker-compose.yml"
# Git Bash hands the Windows docker CLI a /d/... path it cannot always open ("compose logs" fails): use a drive path there.
if command -v cygpath >/dev/null 2>&1; then COMPOSE_FILE="$(cygpath -m "$COMPOSE_FILE")"; fi
# SEATFLOW_ENV_FILE, SEATFLOW_PROJECT and SEATFLOW_COMPOSE_OVERRIDE let a second stack run beside the
# default one (own env file, own Compose project, own image tags and host ports). Unset = the defaults.
# Same drive-path conversion for the two paths a caller may give as /d/... under Git Bash.
if command -v cygpath >/dev/null 2>&1; then
  [ -z "${SEATFLOW_COMPOSE_OVERRIDE:-}" ] || SEATFLOW_COMPOSE_OVERRIDE="$(cygpath -m "$SEATFLOW_COMPOSE_OVERRIDE")"
  [ -z "${SEATFLOW_ENV_FILE:-}" ] || SEATFLOW_ENV_FILE="$(cygpath -m "$SEATFLOW_ENV_FILE")"
fi
ENV_FILE="${SEATFLOW_ENV_FILE:-$ROOT/deploy/compose/.env}"
[ -f "$ENV_FILE" ] || ENV_FILE="$ROOT/deploy/compose/.env.example"
set -a
# shellcheck disable=SC1090
. "$ENV_FILE"
set +a

# MSYS_NO_PATHCONV: Git Bash on Windows would rewrite container paths such as /seat-cli into host paths
compose() {
  local args=(-f "$COMPOSE_FILE")
  [ -z "${SEATFLOW_COMPOSE_OVERRIDE:-}" ] || args+=(-f "$SEATFLOW_COMPOSE_OVERRIDE")
  [ -z "${SEATFLOW_PROJECT:-}" ] || args+=(-p "$SEATFLOW_PROJECT")
  [ -z "${SEATFLOW_ENV_FILE:-}" ] || args+=(--env-file "$SEATFLOW_ENV_FILE")
  MSYS_NO_PATHCONV=1 docker compose "${args[@]}" "$@"
}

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
BOOKING_URL="http://127.0.0.1:${BOOKING_HOST_PORT:-8092}"
PAYMENT_URL="http://127.0.0.1:${PAYMENT_HOST_PORT:-8093}"
NOTIFICATION_URL="http://127.0.0.1:${NOTIFICATION_HOST_PORT:-8094}"
MAILHOG_URL="http://127.0.0.1:${MAILHOG_HOST_PORT:-8025}"
AUDIT_URL="http://127.0.0.1:${AUDIT_HOST_PORT:-8096}"
CATALOG_URL="http://127.0.0.1:${CATALOG_HOST_PORT:-8098}"
GATEWAY_URL="http://127.0.0.1:${GATEWAY_HOST_PORT:-8088}"
PROMETHEUS_URL="http://127.0.0.1:${PROMETHEUS_HOST_PORT:-9090}"
GRAFANA_URL="http://127.0.0.1:${GRAFANA_HOST_PORT:-3000}"
# The simulator's public connector (card tokenization only), the one provider port on the host.
SIM_PUBLIC_URL="http://127.0.0.1:${SIM_PUBLIC_HOST_PORT:-8095}"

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

# kc_booking_token: client-credentials token of seatflow-booking, the client Seat's reservation API and the
# Waiting Room's lease revocation admit
kc_booking_token() {
  curl -fsS -X POST "$KC_BASE/realms/seatflow/protocol/openid-connect/token" \
    -d grant_type=client_credentials -d client_id=seatflow-booking \
    --data-urlencode "client_secret=$BOOKING_CLIENT_SECRET" | jget access_token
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

# ---- Postgres helpers ----
# pw <service> <OWNER|APP> -> password from the environment
pw() { local v; v="$(echo "$1" | tr '[:lower:]' '[:upper:]')_$2_PASSWORD"; echo "${!v}"; }

# sql_as <role> <password> <sql>: connects over the network, so password (scram) auth is exercised
sql_as() {
  compose exec -T -e PGPASSWORD="$2" postgres \
    psql -h postgres -U "$1" -d "$POSTGRES_DB" -tA -v ON_ERROR_STOP=1 -c "$3" | tr -d '\r'
}

# check_java_service <service> <base-url> <another-service>
check_java_service() {
  local svc="$1" url="$2" other="$3" c1 svc_token cid echoed table own

  http GET "$url/actuator/health/readiness"
  assert_eq "readiness is 200" "200" "$HTTP_CODE"

  c1="$(kc_user_token customer1)"
  svc_token="$(kc_svc_token)"

  http GET "$url/v1/probe"
  assert_eq "no token on /v1/probe is 401" "401" "$HTTP_CODE"
  http GET "$url/v1/probe" "$c1"
  assert_eq "customer1 on /v1/probe is 404 (authenticated, no such route)" "404" "$HTTP_CODE"
  http GET "$url/internal/v1/probe" "$c1"
  assert_eq "customer1 on /internal/v1/probe is 403" "403" "$HTTP_CODE"
  http GET "$url/internal/v1/probe" "$svc_token"
  assert_eq "service token on /internal/v1/probe is 404" "404" "$HTTP_CODE"

  http GET "$url/admin/v1/probe"
  assert_eq "no token on /admin/v1/probe is 401" "401" "$HTTP_CODE"
  http GET "$url/admin/v1/probe" "$c1"
  assert_eq "customer1 on /admin/v1/probe is 403" "403" "$HTTP_CODE"
  http GET "$url/admin/v1/probe" "$(kc_user_token support1)"
  assert_eq "support1 on /admin/v1/probe is 403" "403" "$HTTP_CODE"
  http GET "$url/admin/v1/probe" "$svc_token"
  assert_eq "service token on /admin/v1/probe is 403" "403" "$HTTP_CODE"
  # positive control: the 403s above come from the role rule, not from the path
  http GET "$url/admin/v1/probe" "$(kc_user_token admin1)"
  assert_eq "admin1 on /admin/v1/probe is 404" "404" "$HTTP_CODE"

  cid="smoke-$(uuid)"
  echoed="$(curl -sS -m 15 -o /dev/null -D - -H "X-Correlation-Id: $cid" "$url/v1/probe" 2>/dev/null \
    | tr -d '\r' | sed -n 's/^[Xx]-[Cc]orrelation-[Ii][Dd]: *//p')" || echoed=""
  assert_eq "response echoes X-Correlation-Id" "$cid" "$echoed"

  # The client credentials the container was started with work from inside it. The $VARS expand in
  # the container, so the secret never reaches this shell.
  # shellcheck disable=SC2016
  own="$(compose exec -T "$svc" sh -c 'wget -qO- -T 10 --post-data "grant_type=client_credentials&client_id=$SEATFLOW_SECURITY_CLIENT_CLIENTID&client_secret=$SEATFLOW_SECURITY_CLIENT_CLIENTSECRET" "$SEATFLOW_SECURITY_CLIENT_TOKENURL"' 2>/dev/null | jget access_token)" || own=""
  if [ -n "$own" ]; then
    assert_eq "$svc container gets a token as seatflow-$svc" "seatflow-$svc" "$(jwt_claim "$own" azp)"
    assert_eq "that token has the pinned issuer" "$KC_BASE/realms/seatflow" "$(jwt_claim "$own" iss)"
  else
    bad "$svc container cannot get a service token with its configured credentials"
  fi

  for table in flyway_schema_history outbox processed_event; do
    assert_eq "$svc.$table exists" "1" "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
      "SELECT count(*) FROM information_schema.tables WHERE table_schema = '$svc' AND table_name = '$table'")"
  done

  assert_succeeds "${svc}_app can read its own outbox" \
    sql_as "${svc}_app" "$(pw "$svc" APP)" "SELECT count(*) FROM outbox"
  assert_fails_with "${svc}_app cannot CREATE TABLE" "permission denied" \
    sql_as "${svc}_app" "$(pw "$svc" APP)" "CREATE TABLE smoke_forbidden (id int)"
  assert_fails_with "${svc}_app cannot read the $other schema" "permission denied" \
    sql_as "${svc}_app" "$(pw "$svc" APP)" "SELECT * FROM $other.outbox"
  # matches no row, so a missing REVOKE cannot damage the history
  assert_fails_with "${svc}_app cannot write flyway_schema_history" "permission denied" \
    sql_as "${svc}_app" "$(pw "$svc" APP)" "DELETE FROM flyway_schema_history WHERE installed_rank < 0"
}

# catalog_show: the id of a seeded Bengaluru show (no hot screen there) starting tomorrow or later, once Seat knows it
catalog_show() {
  local id i
  for i in $(seq 1 60); do
    id="$(curl -fsS -m 10 "$CATALOG_URL/v1/shows?city=Bengaluru&size=50" 2>/dev/null | js '
      const soon = Date.now() + 24 * 3600 * 1000;
      const s = JSON.parse(require("fs").readFileSync(0,"utf8")).items
        .find(x => !x.hot && Date.parse(x.startsAt) > soon);
      process.stdout.write(s ? s.showId : "");' 2>/dev/null)" || id=""
    if [ -n "$id" ] && [ "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
        "SELECT count(*) FROM seat.show_state WHERE show_id = '$id'")" = 1 ]; then
      printf '%s' "$id"; return 0
    fi
    sleep 1
  done
  return 1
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

# provider_curl <GET|POST> <path> [key|nokey] [json-body] [idempotency-key]
# Calls ledger-service on its own port from inside its container (it has no host port). With "key"
# (default) the first merchant secret key is read from the container's environment, so the value
# never reaches this shell. Sets HTTP_CODE ("000" when it could not run) and HTTP_BODY. The
# container's busybox wget keeps no body on a 4xx/5xx answer, so HTTP_BODY is empty then.
provider_curl() {
  local out
  # shellcheck disable=SC2016  # the $VARS expand in the container
  out="$(compose exec -T ledger-service sh -c '
    m=$1; p=$2; a=$3; b=$4; i=$5; t=$(mktemp)
    set -- -S -T 15 -O "$t"
    [ "$a" != key ] || set -- "$@" --header "Authorization: Bearer ${LEDGER_MERCHANT_SECRET_KEYS%%,*}"
    [ -z "$i" ] || set -- "$@" --header "Idempotency-Key: $i"
    if [ "$m" = POST ]; then set -- "$@" --header "Content-Type: application/json" --post-data "$b"; fi
    wget "$@" "http://127.0.0.1:8080$p" 2> "$t.h" || true
    sed -n "s/^ *HTTP\/[0-9.]* \([0-9][0-9][0-9]\).*/\1/p" "$t.h" | tail -n 1
    cat "$t"; rm -f "$t" "$t.h"' sh "$1" "$2" "${3:-key}" "${4:-}" "${5:-}" 2>/dev/null | tr -d '\r')" || out="000"
  HTTP_CODE="${out%%$'\n'*}"
  [ -n "$HTTP_CODE" ] || HTTP_CODE="000"
  case "$out" in *$'\n'*) HTTP_BODY="${out#*$'\n'}" ;; *) HTTP_BODY="" ;; esac
}
