#!/usr/bin/env bash
# Shared helpers of the provider failure tests (services/ledger/failure). Source this file.
#
# SAFETY: these scenarios stop and kill containers. They run ONLY in their own Compose project
# (default t17fail) with their own env file, and every docker call goes through dc(), which refuses
# the project name "seatflow" (the developer's stack) and an empty one. Nothing here reads
# deploy/compose/.env: the env file is generated from .env.example plus random secrets.
set -uo pipefail

FAILURE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$FAILURE_DIR/../../.." && pwd)"

T17_PROJECT="${T17_PROJECT-t17fail}"
T17_WORK="${T17_WORK:-${TMPDIR:-/tmp}/t17fail-work}"
T17_ENV_FILE="${T17_ENV_FILE:-$T17_WORK/t17fail.env}"
# Host ports of the test stack (127.0.0.1 only). The ledger-service range holds one port per replica.
T17_SIM_PORT="${T17_SIM_PORT:-28095}"
T17_LEDGER_PORT_A="${T17_LEDGER_PORT_A:-28097}"
T17_LEDGER_PORT_B="${T17_LEDGER_PORT_B:-28098}"
T17_SINK_PORT="${T17_SINK_PORT:-28099}"

guard_project() {
  local lower
  lower="$(printf '%s' "$T17_PROJECT" | tr '[:upper:]' '[:lower:]')"
  case "$lower" in
    ""|seatflow|seatflow-*|seatflow_*)
      echo "REFUSED: the failure tests never run in the Compose project '$T17_PROJECT' (it is the developer's stack or empty)." >&2
      exit 2 ;;
  esac
}
guard_project

to_native() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
mkdir -p "$T17_WORK"
BASE_COMPOSE="$(to_native "$ROOT/deploy/compose/docker-compose.yml")"
OVERRIDE_COMPOSE="$(to_native "$FAILURE_DIR/docker-compose.failure.yml")"
SCALED_COMPOSE="$(to_native "$FAILURE_DIR/docker-compose.failure-scaled.yml")"
# Compose resolves a relative bind path against the first file's directory, so the sink gets an absolute one.
export T17_SINK_PY="$(to_native "$FAILURE_DIR/sink.py")"

# Every docker command of the suite is a compose command of the test project.
dc() {
  guard_project
  local files=(-f "$BASE_COMPOSE" -f "$OVERRIDE_COMPOSE")
  [ -z "${T17_SCALED:-}" ] || files+=(-f "$SCALED_COMPOSE")
  MSYS_NO_PATHCONV=1 docker compose -p "$T17_PROJECT" "${files[@]}" \
    --env-file "$(to_native "$T17_ENV_FILE")" --profile ledger "$@"
}

# emit NAME VALUE: one NAME=VALUE line of the env file
emit() { printf '%s=%s
' "$1" "$2"; }
hex() { node -e "process.stdout.write(require('crypto').randomBytes($1).toString('hex'))"; }

# Writes the env file of the test project: placeholders from .env.example, random secrets, remapped ports.
# The values are never printed.
ensure_env() {
  [ -f "$T17_ENV_FILE" ] && return 0
  local api hook
  api="sk_test_k1_$(hex 32)"; hook="whsec_$(hex 32)"
  (
    umask 077
    {
      cat "$ROOT/deploy/compose/.env.example"
      echo
      emit LEDGER_DB_SUPERUSER_PASSWORD "$(hex 16)"
      emit LEDGER_DB_OWNER_PASSWORD "$(hex 16)"
      emit LEDGER_DB_APP_PASSWORD "$(hex 16)"
      emit SIM_DB_PASSWORD "$(hex 16)"
      emit SIM_SERVICE_KEY "$(hex 16)"
      emit PROVIDER_API_KEY "$api"
      emit LEDGER_MERCHANT_SECRET_KEYS "$api"
      emit PROVIDER_WEBHOOK_SECRETS "$hook"
      emit LEDGER_WEBHOOK_SECRETS "$hook"
      emit LEDGER_PUBLISHABLE_KEY "pk_test_$(hex 16)"
      emit SIM_PUBLIC_HOST_PORT "$T17_SIM_PORT"
      # Tokens are minted in bulk by the tests; the default limit (30 a minute) is for a browser.
      emit SIM_TOKENIZE_PER_MINUTE 60000
      emit SIM_TOKENIZE_BURST 5000
      # Required by the interpolation of services that never start here (seat, waiting-room, booking, audit, grafana).
      emit ADMISSION_PUBLIC_KEY_B64 unused-by-the-failure-tests
      emit ADMISSION_PRIVATE_KEY_B64 unused-by-the-failure-tests
      emit TICKET_KEYS_JSON_B64 unused-by-the-failure-tests
      emit AUDIT_CHECKPOINT_KEY_B64 unused-by-the-failure-tests
      emit GRAFANA_ADMIN_PASSWORD unused-by-the-failure-tests
      emit T17_LEDGER_PORT_A "$T17_LEDGER_PORT_A"
      emit T17_LEDGER_PORT_B "$T17_LEDGER_PORT_B"
      emit T17_SINK_PORT "$T17_SINK_PORT"
    } > "$T17_ENV_FILE"
  )
}

# Reads one variable out of the test env file (only the test project's own values).
envval() { grep -m1 "^$1=" "$T17_ENV_FILE" | cut -d= -f2-; }

# ---- results ----
N_OK=0
N_BAD=0
FAILURES=()
ok()  { echo "  ok   $1"; N_OK=$((N_OK + 1)); }
bad() { echo "  FAIL $1"; N_BAD=$((N_BAD + 1)); FAILURES+=("$1"); }
assert_eq() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (expected '$2', got '$3')"; fi; }
note() { echo "  ..   $*"; }

# ---- the stack ----
LEDGER_SERVICES=(ledger-postgres gateway-simulator ledger-service webhook-sink)

# Brings the stack up with no failpoint and no simulator scenario; waits until it is healthy.
stack_up() {
  ensure_env
  T17_FAILPOINT="" SIM_SCENARIO_AUTHORIZE="" SIM_SCENARIO_CAPTURE="" SIM_SCENARIO_VOID="" SIM_SCENARIO_REFUND="" \
    dc up -d --build --wait --wait-timeout 300 "${LEDGER_SERVICES[@]}"
}

# Recreates one service with extra environment (failpoint, simulator scenario) given as VAR=value words.
recreate_with() {
  local svc="$1"; shift
  ( export "$@"; dc up -d --no-deps --force-recreate --wait --wait-timeout 180 "$svc" )
}

# Starts ledger-service with the failpoint (or none) and waits for it.
ledger_with_failpoint() { recreate_with ledger-service "T17_FAILPOINT=$1"; }
simulator_with() { recreate_with gateway-simulator "$@"; }

stack_down() { dc down -v --remove-orphans; }

# ---- database ----
ledger_sql() { dc exec -T ledger-postgres psql -X -q -t -A -U postgres -d ledger_db -c "$1"; }
sim_sql() { dc exec -T ledger-postgres psql -X -q -t -A -U postgres -d gateway_sim_db -c "$1"; }

# ---- the provider API ----
AUTH_HDR="$T17_WORK/auth.hdr"
write_auth() {
  ensure_env
  ( umask 077; printf 'Authorization: Bearer %s\n' "$(envval PROVIDER_API_KEY)" > "$AUTH_HDR" )
}
write_auth
# A ledger-service replica by index (1 or 2); only the first exists unless scaled.
declare -A SCALED_PORT
# Sets SCALED_PORT[1] and [2] from the running replicas (scenario 07 only).
discover_scaled_ports() {
  local i
  for i in 1 2; do SCALED_PORT[$i]="$(dc port --index "$i" ledger-service 8080 2>/dev/null | sed 's/.*://' | tr -d '[:space:]')"; done
}
ledger_url() {
  local i="${1:-1}" p="$T17_LEDGER_PORT_A"
  if [ -n "${T17_SCALED:-}" ]; then p="${SCALED_PORT[$i]:-0}"; elif [ "$i" = "2" ]; then p="$T17_LEDGER_PORT_B"; fi
  echo "http://127.0.0.1:$p"
}
SIM_URL="http://127.0.0.1:$T17_SIM_PORT"
SINK_URL="http://127.0.0.1:$T17_SINK_PORT"

# jget <json> <dotted.path> : prints a value, empty if absent
jget() { node -e '
let o; try { o = JSON.parse(process.argv[1]); } catch (e) { process.exit(0); }
let v = o; for (const k of process.argv[2].split(".")) { if (v == null) break; v = v[k]; }
if (v != null) process.stdout.write(typeof v === "object" ? JSON.stringify(v) : String(v));' "$1" "$2"; }

# mint_token : a single-use card token of the success test card
mint_token() {
  curl -s --max-time 10 -X POST "$SIM_URL/v1/card-tokens" \
    -H "Authorization: Bearer $(envval LEDGER_PUBLISHABLE_KEY)" -H 'Content-Type: application/json' \
    -d '{"number":"4111111111111111","expiryMonth":12,"expiryYear":2035,"cvc":"123"}' |
    sed -n 's/.*"token":"\([^"]*\)".*/\1/p'
}

# payment_body <reference> <amountMinor> <token> [captureBy]
payment_body() {
  local cb="${4:-$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ)}"
  printf '{"reference":"%s","amountMinor":%s,"currency":"INR","method":{"type":"CARD","cardToken":"%s"},"captureBy":"%s","metadata":{"bookingId":"%s"}}' \
    "$1" "$2" "$3" "$cb" "$1"
}

# api <replica> <method> <path> <idempotency-key|-> [body-file]   prints "<http-code> <body>"; code 000 on no answer
api() {
  local replica="$1" method="$2" path="$3" key="$4" bodyfile="${5:-}" out code
  local args=(-s --max-time 30 -o - -w '\n%{http_code}' -X "$method" -H @"$AUTH_HDR" -H 'Content-Type: application/json')
  [ "$key" = "-" ] || args+=(-H "Idempotency-Key: $key")
  [ -z "$bodyfile" ] || args+=(--data-binary @"$bodyfile")
  out="$(curl "${args[@]}" "$(ledger_url "$replica")$path" 2>/dev/null)" || true
  code="${out##*$'\n'}"
  [ -n "$code" ] || code=000
  echo "$code ${out%$'\n'*}"
}

# wait_until <seconds> <description> <command...> : polls once a second
wait_until() {
  local limit="$1" what="$2" end; shift 2
  end=$((SECONDS + limit))
  while [ $SECONDS -lt $end ]; do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  bad "timed out after ${limit}s waiting for: $what"
  return 1
}

# ---- the webhook sink ----
sink_json() { curl -sf --max-time 5 "$SINK_URL/received"; }
# ids of the webhook events the sink acknowledged (verified signature), one per line, sorted
sink_ids() { strict sink_json | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{const r=JSON.parse(s);console.log([...new Set(r.filter(x=>x.verified).map(x=>x.id))].sort().join("\n"))}catch(e){}})'; }
sink_bad_signatures() { sink_json | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{console.log(JSON.parse(s).filter(x=>!x.verified).length)}catch(e){console.log(-1)}})'; }

# ---- the invariants ----
# webhooks_drained : no PENDING webhook_event left
webhooks_drained() { [ "$(ledger_sql "SELECT count(*) FROM webhook_event WHERE status = 'PENDING'")" = "0" ]; }

# assert_invariants <scenario name> : the checks every scenario ends with. All counts must be 0.
# The invariant queries, one place: assert_invariants runs them and 08-invariant-controls.sh proves they can fail.
INV_BALANCE="SELECT count(*) FROM (SELECT transaction_id FROM entries GROUP BY transaction_id, currency HAVING sum(CASE WHEN direction='DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0) x"
INV_ONE_CHARGE="SELECT count(*) FROM (SELECT reference FROM transactions WHERE transaction_type='CHARGE' GROUP BY reference HAVING count(*) > 1) x"
INV_FAILED_NO_POSTING="SELECT count(*) FROM provider_payment p WHERE p.status='FAILED' AND EXISTS (SELECT 1 FROM transactions t WHERE t.idempotency_key = 'pay:' || p.payment_id)"
INV_NO_PENDING="SELECT count(*) FROM webhook_event WHERE status = 'PENDING'"
INV_NO_DEAD="SELECT count(*) FROM webhook_event WHERE status = 'DEAD'"
INV_SIM_ONCE="SELECT count(*) FROM (SELECT scope FROM sim_operation WHERE status='SUCCEEDED' GROUP BY scope HAVING count(*) > 1) x"

assert_invariants() {
  local n="$1"
  # Delivery is part of the end state: give the poller time to drain what is owed.
  wait_until "${WEBHOOK_DRAIN_SECONDS:-240}" "$n: every webhook_event delivered" webhooks_drained || true
  assert_eq "$n: every transaction balances" 0 "$(ledger_sql "$INV_BALANCE")"
  assert_eq "$n: no reference is charged twice" 0 "$(ledger_sql "$INV_ONE_CHARGE")"
  assert_eq "$n: no failed payment has a posting" 0 "$(ledger_sql "$INV_FAILED_NO_POSTING")"
  assert_eq "$n: no webhook left PENDING" 0 "$(ledger_sql "$INV_NO_PENDING")"
  assert_eq "$n: no webhook DEAD" 0 "$(ledger_sql "$INV_NO_DEAD")"
  assert_eq "$n: no card operation succeeded twice" 0 "$(sim_sql "$INV_SIM_ONCE")"
}

# End-state checks beyond the shared invariants: the ledger and the card network agree, per payment.
# A query that cannot run must fail the check that needed it, not read as "nothing missing".
SQL_FLAG="$T17_WORK/query-failed"
strict() { local out; if out="$("$@")"; then [ -z "$out" ] || echo "$out"; else : > "$SQL_FLAG"; return 1; fi; }
assert_no_query_failed() { if [ -e "$SQL_FLAG" ]; then bad "$1: a database or sink query failed, so the comparison above proves nothing"; rm -f "$SQL_FLAG"; else ok "$1: every comparison query ran"; fi; }

assert_card_and_ledger_agree() {
  local n="$1" v missing
  rm -f "$SQL_FLAG"
  v="$(strict ledger_sql "SELECT count(*) FROM provider_payment p WHERE p.status='SUCCEEDED' AND NOT EXISTS (SELECT 1 FROM transactions t WHERE t.idempotency_key='pay:'||p.payment_id AND t.transaction_type='CHARGE' AND t.status='POSTED')")"
  assert_eq "$n: every succeeded payment has its CHARGE" 0 "$v"
  v="$(strict ledger_sql "SELECT count(*) FROM transactions t WHERE t.idempotency_key LIKE 'pay:%' AND NOT EXISTS (SELECT 1 FROM provider_payment p WHERE 'pay:'||p.payment_id=t.idempotency_key AND p.status='SUCCEEDED')")"
  assert_eq "$n: every CHARGE belongs to a succeeded payment" 0 "$v"
  # Every succeeded payment was captured at the card exactly once (a second success is impossible by the index).
  missing="$(comm -23 <(strict ledger_sql "SELECT payment_id FROM provider_payment WHERE status='SUCCEEDED'" | sort) \
    <(strict sim_sql "SELECT replace(scope, ':capture', '') FROM sim_operation WHERE status='SUCCEEDED' AND scope LIKE '%:capture'" | sort) | grep -c . || true)"
  assert_eq "$n: every succeeded payment was captured at the card" 0 "$missing"
  # A card refund the ledger shows as SUCCEEDED happened once; every refund the ledger posted was also made at the card.
  missing="$(comm -23 <(strict ledger_sql "SELECT refund_id FROM provider_refund WHERE status='SUCCEEDED'" | sort) \
    <(strict sim_sql "SELECT replace(scope, ':refund', '') FROM sim_operation WHERE status='SUCCEEDED' AND scope LIKE '%:refund'" | sort) | grep -c . || true)"
  assert_eq "$n: every succeeded refund was made at the card" 0 "$missing"
  v="$(strict ledger_sql "SELECT count(*) FROM provider_refund r WHERE r.status='SUCCEEDED' AND NOT EXISTS (SELECT 1 FROM transactions t WHERE t.idempotency_key='rfnd:'||r.refund_id AND t.transaction_type='REFUND' AND t.status='POSTED')")"
  assert_eq "$n: every succeeded refund has its REFUND posting" 0 "$v"
  v="$(strict ledger_sql "SELECT count(*) FROM transactions t WHERE t.idempotency_key LIKE 'rfnd:%' AND NOT EXISTS (SELECT 1 FROM provider_refund r WHERE 'rfnd:'||r.refund_id=t.idempotency_key AND r.status='SUCCEEDED')")"
  assert_eq "$n: every REFUND posting belongs to a succeeded refund" 0 "$v"
  assert_no_query_failed "$n"
}

# Webhooks the sink holds must be exactly the ones the ledger marked DELIVERED (each delivered, none invented).
assert_sink_matches_ledger() {
  local n="$1" ledger sink missing
  rm -f "$SQL_FLAG"
  ledger="$(strict ledger_sql "SELECT id FROM webhook_event WHERE status='DELIVERED' ORDER BY id")"
  sink="$(sink_ids)"; [ -n "$ledger" ] || [ -n "$sink" ] || true
  missing="$(comm -23 <(echo "$ledger" | sort) <(echo "$sink" | sort) | grep -c . || true)"
  assert_eq "$n: every delivered webhook_event reached the sink" 0 "$missing"
  assert_eq "$n: the sink saw no bad signature" 0 "$(sink_bad_signatures)"
  assert_no_query_failed "$n"
}

scenario_summary() {
  echo "  -> $N_OK passed, $N_BAD failed"
  [ "$N_BAD" -eq 0 ]
}

# ---- helpers shared by the scenarios ----
# new_payment <run> <n> [amount] : writes the request body to $W/body-<n>.json and echoes the reference
# (needs $W). Fails if no token could be minted.
new_payment() {
  local ref="$1-$2" tok
  tok="$(mint_token)"
  [ -n "$tok" ] || { bad "could not mint a card token"; return 1; }
  payment_body "$ref" "${3:-45000}" "$tok" > "$W/body-$2.json"
  echo "$ref"
}
payment_id_of() { ledger_sql "SELECT payment_id FROM provider_payment WHERE reference='$1'"; }
payment_status_of() { ledger_sql "SELECT status FROM provider_payment WHERE reference='$1'"; }
refund_id_of() { ledger_sql "SELECT refund_id FROM provider_refund WHERE reference='$1'"; }
refund_status_of() { ledger_sql "SELECT status FROM provider_refund WHERE reference='$1'"; }
# card_successes <scope> : how many times the card network applied the operation (0 or 1)
card_successes() { sim_sql "SELECT count(*) FROM sim_operation WHERE scope='$1' AND status='SUCCEEDED'"; }
charges_of() { ledger_sql "SELECT count(*) FROM transactions WHERE idempotency_key='pay:$1'"; }
refund_postings_of() { ledger_sql "SELECT count(*) FROM transactions WHERE idempotency_key='rfnd:$1'"; }
# halted : the ledger-service container logged that a failpoint halted it
halted() { dc logs --no-log-prefix ledger-service 2>/dev/null | grep -q 'alert=FAILPOINT_HALT'; }
status_is() { [ "$(payment_status_of "$1")" = "$2" ]; }
refund_is() { [ "$(refund_status_of "$1")" = "$2" ]; }

# Creates a payment that must succeed through the normal path; echoes its reference (needs $W).
make_succeeded_payment() {
  local run="$1" n="$2" ref r
  ref="$(new_payment "$run" "$n")" || return 1
  r="$(api 1 POST /v1/payments "booking:$ref:charge" "$W/body-$n.json")"
  wait_until 60 "payment $ref succeeded" status_is "$ref" SUCCEEDED || return 1
  echo "$ref"
}

# Kills one ledger-service replica (1 or 2) with SIGKILL. The id comes from this project's own
# `compose ps`, never from a name typed here.
kill_replica() {
  local id n
  for id in $(dc ps -q ledger-service); do
    n="$(MSYS_NO_PATHCONV=1 docker inspect --format '{{ index .Config.Labels "com.docker.compose.container-number" }}' "$id")"
    if [ "$n" = "$1" ]; then MSYS_NO_PATHCONV=1 docker kill "$id" >/dev/null; return 0; fi
  done
  return 1
}

# wait_eq <seconds> <description> <expected> <command...> : polls until the command's output equals expected.
# (wait_until with test "$(cmd)" = x would run cmd once, while the arguments are built.)
eq_now() { local want="$1"; shift; [ "$("$@")" = "$want" ]; }
wait_eq() { local limit="$1" what="$2" want="$3"; shift 3; wait_until "$limit" "$what" eq_now "$want" "$@"; }
count_succeeded_of() { ledger_sql "SELECT count(*) FROM provider_payment WHERE reference LIKE '$1-%' AND status='SUCCEEDED'"; }
