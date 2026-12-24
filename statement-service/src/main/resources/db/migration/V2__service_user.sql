-- The service has its own user, see db/setup.sql. What is not listed here is refused by PostgreSQL.
GRANT SELECT ON flyway_schema_history TO statement_service;
GRANT SELECT, INSERT ON statement_lines TO statement_service;
