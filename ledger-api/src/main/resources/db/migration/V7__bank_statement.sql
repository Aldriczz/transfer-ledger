-- A copy of the statement of the bank, with one line for each payment that left the account.
CREATE TABLE bank_statement_lines (
    -- The number that the bank gave the line. Reading a line twice changes nothing.
    number      bigint PRIMARY KEY,
    -- For our payments this is the id of the payout. The bank may also send something else.
    key         text NOT NULL,
    amount      bigint NOT NULL,
    booked_at   timestamptz NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX bank_statement_lines_key ON bank_statement_lines (key);
CREATE TRIGGER bank_statement_lines_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON bank_statement_lines
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- One row for all instances: when the statement was last read to its end, and what the end was.
CREATE TABLE bank_statement_reading (
    only_row    boolean PRIMARY KEY DEFAULT true CHECK (only_row),
    read_at     timestamptz,
    last_number bigint NOT NULL DEFAULT 0
);
INSERT INTO bank_statement_reading DEFAULT VALUES;

GRANT SELECT, INSERT ON bank_statement_lines TO ledger_service;
GRANT SELECT, UPDATE (read_at, last_number) ON bank_statement_reading TO ledger_service;
