#!/usr/bin/env bash
# 08: negative controls. Each invariant query of lib.sh is run against a deliberately broken copy of the
# data (inside a transaction that is rolled back) and must report it. A check that cannot fail proves
# nothing. Runs last, on the rows the other scenarios left; nothing it does is kept.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$here/lib.sh"

# control <name> <ledger|sim> <breaking statements> <invariant query> : the query must count at least 1
control() {
  local name="$1" db="$2" breakit="$3" query="$4" v fn=ledger_sql
  [ "$db" = sim ] && fn=sim_sql
  v="$($fn "BEGIN; SET LOCAL session_replication_role = replica; $breakit; $query; ROLLBACK" | tail -n 1)"
  if [ "${v:-0}" -ge 1 ] 2>/dev/null; then ok "08: the check '$name' reports a broken state ($v)"; else bad "08: the check '$name' did NOT see a broken state (got '$v')"; fi
}

control "every transaction balances" ledger \
  "UPDATE entries SET amount_minor = amount_minor + 1 WHERE id = (SELECT id FROM entries LIMIT 1)" "$INV_BALANCE"
control "no reference is charged twice" ledger \
  "INSERT INTO transactions (idempotency_key, status, transaction_type, request_payload_hash, reference) SELECT 'control-dup', status, transaction_type, request_payload_hash, reference FROM transactions WHERE transaction_type='CHARGE' LIMIT 1" "$INV_ONE_CHARGE"
control "no failed payment has a posting" ledger \
  "UPDATE provider_payment SET status='FAILED' WHERE payment_id = (SELECT payment_id FROM provider_payment WHERE status='SUCCEEDED' LIMIT 1)" "$INV_FAILED_NO_POSTING"
control "no webhook left PENDING" ledger \
  "UPDATE webhook_event SET status='PENDING' WHERE id = (SELECT id FROM webhook_event LIMIT 1)" "$INV_NO_PENDING"
control "no webhook DEAD" ledger \
  "UPDATE webhook_event SET status='DEAD' WHERE id = (SELECT id FROM webhook_event LIMIT 1)" "$INV_NO_DEAD"
control "no card operation succeeded twice" sim \
  "DROP INDEX sim_operation_one_success; INSERT INTO sim_operation (key, scope, status) SELECT key || '-control', scope, status FROM sim_operation WHERE status='SUCCEEDED' LIMIT 1" "$INV_SIM_ONCE"

# and the data is untouched afterwards
assert_invariants "08"
scenario_summary
