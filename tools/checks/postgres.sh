#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "postgres:"

# pw <service> <OWNER|APP> -> password from the environment
pw() { local v; v="$(echo "$1" | tr '[:lower:]' '[:upper:]')_$2_PASSWORD"; echo "${!v}"; }

# sql_as <role> <password> <sql>: connects over the network, so password (scram) auth is exercised
sql_as() {
  compose exec -T -e PGPASSWORD="$2" postgres \
    psql -h postgres -U "$1" -d "$POSTGRES_DB" -tA -v ON_ERROR_STOP=1 -c "$3" | tr -d '\r'
}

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
