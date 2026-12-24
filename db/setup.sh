#!/bin/sh
# The PostgreSQL image runs this once, when its data folder is empty.
set -e
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres \
  -v ledger_owner_password="${LEDGER_OWNER_PASSWORD:?}" \
  -v ledger_service_password="${LEDGER_SERVICE_PASSWORD:?}" \
  -v statement_owner_password="${STATEMENT_OWNER_PASSWORD:?}" \
  -v statement_service_password="${STATEMENT_SERVICE_PASSWORD:?}" \
  -f /setup/setup.sql
