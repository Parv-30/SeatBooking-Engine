#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "postgres:"

cleanup() {
  for s in audit booking; do
    sql_as "${s}_owner" "$(pw "$s" OWNER)" "DROP TABLE IF EXISTS ${s}.smoke_t" >/dev/null 2>&1 || true
  done
}
trap cleanup EXIT
cleanup

schemas="$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
  "SELECT count(*) FROM information_schema.schemata WHERE schema_name IN ('seat','booking','payment','catalog','audit','notification')")"
assert_eq "all six service schemas exist" "6" "$schemas"

kc_db="$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM pg_database WHERE datname = 'keycloak'")"
assert_eq "keycloak database exists" "1" "$kc_db"

# The container gets only what the server and the init script need, never the whole .env.
# printenv prints nothing here: only the exit code is used, so no value can reach the output.
for var in ADMISSION_PRIVATE_KEY_B64 ADMISSION_PUBLIC_KEY_B64 SVC_CLIENT_SECRET BOOKING_CLIENT_SECRET \
  PAYMENT_CLIENT_SECRET NOTIFICATION_CLIENT_SECRET REDIS_PASSWORD KEYCLOAK_ADMIN_PASSWORD DEV_USER_PASSWORD; do
  assert_eq "postgres container has no $var" "absent" \
    "$(compose exec -T postgres sh -c "printenv $var >/dev/null && echo present || echo absent" | tr -d '\r')"
done

sql_as audit_owner "$(pw audit OWNER)" "CREATE TABLE audit.smoke_t (id int)" >/dev/null
sql_as booking_owner "$(pw booking OWNER)" "CREATE TABLE booking.smoke_t (id int)" >/dev/null

assert_succeeds "audit_app can INSERT"   sql_as audit_app "$(pw audit APP)" "INSERT INTO audit.smoke_t VALUES (1)"
assert_eq "audit_app can SELECT" "1" "$(sql_as audit_app "$(pw audit APP)" "SELECT count(*) FROM audit.smoke_t")"
assert_fails_with "audit_app cannot UPDATE" "permission denied" sql_as audit_app "$(pw audit APP)" "UPDATE audit.smoke_t SET id = 2"
assert_fails_with "audit_app cannot DELETE" "permission denied" sql_as audit_app "$(pw audit APP)" "DELETE FROM audit.smoke_t"
assert_fails_with "audit_app cannot TRUNCATE" "permission denied" sql_as audit_app "$(pw audit APP)" "TRUNCATE audit.smoke_t"

assert_succeeds "booking_app can INSERT and UPDATE its own schema" \
  sql_as booking_app "$(pw booking APP)" "INSERT INTO booking.smoke_t VALUES (1); UPDATE booking.smoke_t SET id = 2"
assert_fails_with "seat_app cannot read the booking schema" "permission denied" \
  sql_as seat_app "$(pw seat APP)" "SELECT * FROM booking.smoke_t"
assert_fails_with "wrong password is rejected" "password authentication failed" \
  sql_as audit_app "wrong-password" "SELECT 1"

finish
