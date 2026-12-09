#!/usr/bin/env bash
# The ledger provider's own Postgres (profile "ledger"): two databases and their roles.
#   ledger_db       ledger_owner runs Flyway and owns the tables, ledger_app is the runtime role
#   gateway_sim_db  sim_app owns it (the simulator migrates and runs as one role)
# Runs only on first initialisation of the ledger-pgdata volume.
set -euo pipefail

owner_pw="${LEDGER_DB_OWNER_PASSWORD:?LEDGER_DB_OWNER_PASSWORD is not set}"
app_pw="${LEDGER_DB_APP_PASSWORD:?LEDGER_DB_APP_PASSWORD is not set}"
sim_pw="${SIM_DB_PASSWORD:?SIM_DB_PASSWORD is not set}"

# psql quotes the :'name' variables, so a password never becomes SQL text.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v owner_pw="$owner_pw" -v app_pw="$app_pw" -v sim_pw="$sim_pw" <<'SQL'
CREATE ROLE ledger_owner LOGIN PASSWORD :'owner_pw';
CREATE ROLE ledger_app LOGIN PASSWORD :'app_pw';
CREATE ROLE sim_app LOGIN PASSWORD :'sim_pw';

ALTER DATABASE ledger_db OWNER TO ledger_owner;
CREATE DATABASE gateway_sim_db OWNER sim_app;
REVOKE CONNECT, TEMPORARY ON DATABASE ledger_db FROM PUBLIC;
REVOKE CONNECT, TEMPORARY ON DATABASE gateway_sim_db FROM PUBLIC;
GRANT CONNECT ON DATABASE ledger_db TO ledger_app;

GRANT USAGE ON SCHEMA public TO ledger_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_owner IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ledger_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_owner IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO ledger_app;
SQL
