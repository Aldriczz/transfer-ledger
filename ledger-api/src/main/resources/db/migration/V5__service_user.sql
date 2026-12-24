-- The service has its own user, see db/setup.sql. What is not listed here is refused by PostgreSQL.
-- A user who does not own a table also cannot switch off its triggers.
GRANT SELECT ON flyway_schema_history TO ledger_service;

-- History: read and add. No UPDATE, DELETE or TRUNCATE.
GRANT SELECT, INSERT ON transfers, postings TO ledger_service;

-- Not may_go_negative and not balance: an account always starts empty, and none of them can create money.
GRANT SELECT, INSERT (id, owner_id, name), UPDATE (balance) ON accounts TO ledger_service;

-- Not is_operator: the service cannot give anybody more rights.
GRANT SELECT ON customers TO ledger_service;

-- The amount and the destination of a payout never change.
GRANT SELECT, INSERT, UPDATE (state, finish_transfer_id, attempts, next_attempt_at, claimed_until, last_problem,
                              updated_at, first_attempt_at, needs_person) ON payouts TO ledger_service;

GRANT SELECT, INSERT, UPDATE (published_at), DELETE ON outbox TO ledger_service;

-- login_attempts gets no rights, because Redis counts the attempts now. The table goes in the next release:
-- instances of the release before this one still use it while they are being replaced.
