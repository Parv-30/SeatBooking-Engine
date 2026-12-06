#!/usr/bin/env bash
# End-to-end check of a running stack (`make up`). Creates its own accounts on every run.
set -euo pipefail
cd "$(dirname "$0")"

# base_url <service> <container port>: the published address, whatever the host port is.
base_url() {
  local address
  address=$(docker compose port "$1" "$2")
  echo "http://$address"
}

LEDGER=${LEDGER_URL:-$(base_url ledger-service 8090)}
SIMULATOR=${GATEWAY_SIM_URL:-$(base_url gateway-simulator 8084)}

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

# request <curl args...>: sets CODE and BODY.
request() {
  local response
  response=$(curl -sS --max-time 15 -w '\n%{http_code}' "$@") || fail "request failed: ${*: -1}"
  CODE=${response##*$'\n'}
  BODY=${response%$'\n'*}
}

expect() {
  [ "$CODE" = "$1" ] || fail "$2: expected $1, got $CODE $BODY"
  echo "ok: $2 ($CODE)"
}

contains() {
  case "$BODY" in
    *"$1"*) ;;
    *) fail "$2: no $1 in $BODY" ;;
  esac
}

json=(-H 'Content-Type: application/json')
run="smoke-$(date +%s)-$$"
source_ref="$run-a"
target_ref="$run-b"

request "$LEDGER/actuator/health"
expect 200 "ledger-service health"
request "$SIMULATOR/actuator/health"
expect 200 "gateway-simulator health"

for ref in "$source_ref" "$target_ref"; do
  request "${json[@]}" -d "{\"accountRef\":\"$ref\",\"currency\":\"USD\"}" "$LEDGER/accounts"
  expect 201 "create account $ref"
done

transfer() { # <idempotency key> <debit> <credit> <amount> [extra curl args]
  local key=$1 debit=$2 credit=$3 amount=$4
  shift 4
  request "${json[@]}" -H "Idempotency-Key: $key" "$@" \
    -d "{\"debitAccountRef\":\"$debit\",\"creditAccountRef\":\"$credit\",\"amountMinor\":$amount,\"currency\":\"USD\"}" \
    "$LEDGER/transactions"
}

transfer "$run-fund" external-clearing-USD "$source_ref" 10000 -H 'X-Internal-Caller: smoke'
expect 201 "fund from external-clearing-USD"
transfer "$run-move" "$source_ref" "$target_ref" 2500
expect 201 "transfer"
transfer "$run-move" "$source_ref" "$target_ref" 2500
expect 200 "transfer replay"
transfer "$run-overdraft" "$source_ref" "$target_ref" 7501
expect 422 "overdraft refused"

request "$LEDGER/accounts/$source_ref"
expect 200 "read source account"
contains '"balanceMinor":7500' "source balance"
request "$LEDGER/accounts/$target_ref"
expect 200 "read target account"
contains '"balanceMinor":2500' "target balance"

request -X POST "$LEDGER/reconciliation/runs"
expect 200 "reconciliation run"
for field in '"status":"COMPLETED"' '"entriesImbalanceCount":0' '"outboxMissingCount":0' '"outboxStuckCount":0'; do
  contains "$field" "reconciliation"
done

request "${json[@]}" -d '{}' "$LEDGER/transfers/cross-currency"
expect 404 "cross-currency route is off"

echo "smoke test passed"
