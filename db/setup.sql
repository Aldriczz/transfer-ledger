-- Creates the databases and their users. An administrator runs it once, before the first migration.
-- psql replaces :'name' by a value: psql -v ledger_owner_password=... -v ... -f setup.sql
-- The owner creates and changes the tables. The service only gets the rights that the migrations give it.

CREATE ROLE ledger_owner LOGIN PASSWORD :'ledger_owner_password';
CREATE ROLE ledger_service LOGIN PASSWORD :'ledger_service_password';
CREATE ROLE statement_owner LOGIN PASSWORD :'statement_owner_password';
CREATE ROLE statement_service LOGIN PASSWORD :'statement_service_password';

-- On a managed server the administrator is no superuser. He must be a member of a role to give it a database.
GRANT ledger_owner, statement_owner TO CURRENT_USER;

CREATE DATABASE ledger OWNER ledger_owner;
CREATE DATABASE statements OWNER statement_owner;

-- By default every user may connect to every database.
REVOKE ALL ON DATABASE ledger, statements FROM PUBLIC;
GRANT CONNECT ON DATABASE ledger TO ledger_service;
GRANT CONNECT ON DATABASE statements TO statement_service;
