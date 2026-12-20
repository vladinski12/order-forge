#!/bin/bash
# Creates the ledger's three database users (SPECS §5.3). Postgres runs it as the superuser, once,
# on the first start with an empty data folder. Used by compose.yaml and by the *IT tests.
set -euo pipefail

: "${LEDGER_OWNER_PASSWORD:?}" "${LEDGER_APP_PASSWORD:?}" "${LEDGER_READONLY_PASSWORD:?}"

# \getenv keeps the passwords out of the process list, unlike psql's -v option.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'EOSQL'
\getenv owner_password LEDGER_OWNER_PASSWORD
\getenv app_password LEDGER_APP_PASSWORD
\getenv readonly_password LEDGER_READONLY_PASSWORD

-- Postgres logs the text of failed statements, which here would include a password.
SET log_statement = 'none';
SET log_min_error_statement = 'panic';

-- All or nothing: Postgres never runs this script again, so a half-finished setup would stay.
BEGIN;

CREATE ROLE ledger_owner LOGIN PASSWORD :'owner_password';
CREATE ROLE ledger_app LOGIN PASSWORD :'app_password';
CREATE ROLE ledger_readonly LOGIN PASSWORD :'readonly_password';

-- A transaction left open and idle can't hold its locks forever. Set here because ledger_owner,
-- which runs the migrations, may not change another role.
ALTER ROLE ledger_app SET idle_in_transaction_session_timeout = '30s';

-- Migrations create everything in public, so only ledger_owner may create objects there.
ALTER SCHEMA public OWNER TO ledger_owner;

-- Temporary tables are found before real ones, so they could stand in for ledger tables in the
-- service's own queries. Postgres lets every user create them by default.
REVOKE TEMPORARY ON DATABASE :"DBNAME" FROM PUBLIC;

-- Large objects (files stored inside Postgres) aren't covered by table permissions: by default
-- even a read-only user can create them and fill the disk. The ledger doesn't use them.
REVOKE EXECUTE ON FUNCTION lo_creat(INTEGER), lo_create(OID), lo_from_bytea(OID, BYTEA) FROM PUBLIC;

COMMIT;
EOSQL
