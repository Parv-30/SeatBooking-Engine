#!/usr/bin/env bash
# Shows that a hand-edited audit row is caught: forges the newest row's correlation id as the schema owner,
# lets the verifier find it and takes the forgery out again. Needs the running stack and one audit row.
# HOLD=seconds keeps the forgery in place so the running service raises its alert.
. "$(dirname "$0")/../lib.sh"

owner() { sql_as audit_owner "$(pw audit OWNER)" "$1"; }
verify() { compose exec -T audit /audit -verify; }
fail() { echo "FAIL: $1"; exit 1; }

id="$(owner "SELECT id FROM audit_event WHERE kind = 'EVENT' ORDER BY id DESC LIMIT 1")"
[ -n "$id" ] || { echo "no audit rows yet: run make smoke first"; exit 2; }
compose exec -T audit /audit -checkpoint

echo "1. verify before:"
verify || fail "the trail does not verify before the demo touches it"

echo "2. the application role cannot edit row $id:"
if out="$(sql_as audit_app "$(pw audit APP)" "UPDATE audit_event SET event_type = 'X' WHERE id = $id" 2>&1)"; then
  fail "audit_app was allowed to edit an audit row"
fi
echo "$out"
[[ "$out" == *"permission denied"* ]] || fail "the edit failed for another reason"

echo "3. the schema owner edits row $id by hand:"
restore() {
  owner "UPDATE audit_event SET canonical_payload = replace(canonical_payload, '\"correlationId\":\"FORGED-', '\"correlationId\":\"') WHERE id = $id"
}
trap restore EXIT
out="$(owner "UPDATE audit_event SET canonical_payload = replace(canonical_payload, '\"correlationId\":\"', '\"correlationId\":\"FORGED-') WHERE id = $id AND canonical_payload LIKE '%\"correlationId\":\"%'")"
echo "$out"
[ "$out" = "UPDATE 1" ] || fail "row $id was not edited"

echo "4. verify after (expected to fail):"
rc=0
out="$(verify)" || rc=$?
echo "$out"
# Exit 1 is a break; 2 means the verifier did not run, which detects nothing.
[ "$rc" = 1 ] && [[ "$out" == *'"reason":"HASH"'* ]] || fail "the edit was not detected (exit $rc)"
echo "detected"
[ -z "${HOLD:-}" ] || { echo "keeping the edit for ${HOLD}s so the running service raises the alert"; sleep "$HOLD"; }

echo "5. restoring:"
restore
trap - EXIT
verify || fail "the trail does not verify after the restore"
