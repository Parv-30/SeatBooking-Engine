#!/usr/bin/env bash
# Creates one schema per service with an owner role (migrations) and an app role (runtime).
# Runs only on first initialisation of the data volume (use `make reset` to re-run).
set -euo pipefail

SERVICES="seat booking payment catalog audit notification"

run_sql() {
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" "$@"
}

for svc in $SERVICES; do
  upper="$(echo "$svc" | tr '[:lower:]' '[:upper:]')"
  owner_var="${upper}_OWNER_PASSWORD"
  app_var="${upper}_APP_PASSWORD"
  owner_pw="${!owner_var:?$owner_var is not set}"
  app_pw="${!app_var:?$app_var is not set}"

  if [ "$svc" = "audit" ]; then
    table_privs="SELECT, INSERT"
  else
    table_privs="SELECT, INSERT, UPDATE, DELETE"
  fi

  run_sql <<SQL
CREATE ROLE ${svc}_owner LOGIN PASSWORD '${owner_pw}';
CREATE ROLE ${svc}_app LOGIN PASSWORD '${app_pw}';
CREATE SCHEMA ${svc} AUTHORIZATION ${svc}_owner;
REVOKE ALL ON SCHEMA ${svc} FROM PUBLIC;
GRANT USAGE ON SCHEMA ${svc} TO ${svc}_app;
ALTER ROLE ${svc}_owner SET search_path = ${svc};
ALTER ROLE ${svc}_app SET search_path = ${svc};
ALTER DEFAULT PRIVILEGES FOR ROLE ${svc}_owner IN SCHEMA ${svc} GRANT ${table_privs} ON TABLES TO ${svc}_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ${svc}_owner IN SCHEMA ${svc} GRANT USAGE, SELECT ON SEQUENCES TO ${svc}_app;
SQL
done

# tools/reconcile reads the money schemas with one SELECT-only role (RFC 0002 section 13). The tables are
# created later by each service's migrations, so the grant is a default privilege of their owner. Without
# the password (a test that does not reconcile) there is no role. The grant covers whole tables, contact data
# and card_token included: the tables do not exist yet, so columns cannot be granted here.
if [ -n "${RECONCILE_DB_PASSWORD:-}" ]; then
  run_sql <<SQL
CREATE ROLE reconcile_ro LOGIN CONNECTION LIMIT 5 PASSWORD '${RECONCILE_DB_PASSWORD}';
ALTER ROLE reconcile_ro SET default_transaction_read_only = on;
SQL
  for svc in seat booking payment; do
    run_sql <<SQL
GRANT USAGE ON SCHEMA ${svc} TO reconcile_ro;
ALTER DEFAULT PRIVILEGES FOR ROLE ${svc}_owner IN SCHEMA ${svc} GRANT SELECT ON TABLES TO reconcile_ro;
SQL
  done
else
  echo "RECONCILE_DB_PASSWORD is not set: role reconcile_ro is not created"
fi

kc_pw="${KEYCLOAK_DB_PASSWORD:?KEYCLOAK_DB_PASSWORD is not set}"
run_sql -c "CREATE ROLE keycloak LOGIN PASSWORD '${kc_pw}'"
run_sql -c "CREATE DATABASE keycloak OWNER keycloak"
