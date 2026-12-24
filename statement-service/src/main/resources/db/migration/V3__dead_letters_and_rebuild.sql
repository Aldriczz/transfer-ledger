-- Events that could not become a statement line. Kafka deletes them after a week, this table does not.
CREATE TABLE dead_letters (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kafka_partition int NOT NULL,
    kafka_offset    bigint NOT NULL,
    failed_at       timestamptz NOT NULL,
    message_key     text,
    -- Bytes and not text, because a broken message may contain what PostgreSQL does not accept as text.
    message         bytea,
    problem         text NOT NULL,
    closed_at       timestamptz,
    closed_by       uuid,
    -- Why it needs no more work.
    closed_as       text CHECK (closed_as IN ('RESENT', 'DROPPED')),
    note            text,
    CONSTRAINT closed_completely CHECK ((closed_at IS NULL) = (closed_as IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL)),
    -- Makes it harmless when Kafka delivers one twice.
    UNIQUE (kafka_partition, kafka_offset, failed_at)
);
CREATE INDEX dead_letters_open ON dead_letters (id) WHERE closed_at IS NULL;

GRANT SELECT, INSERT, UPDATE (closed_at, closed_by, closed_as, note) ON dead_letters TO statement_service;

-- Statements are a copy of the ledger's history. A rebuild corrects and removes lines.
GRANT UPDATE, DELETE ON statement_lines TO statement_service;
-- The rebuild goes through the lines in the order of this number.
CREATE INDEX statement_lines_posting ON statement_lines (posting_id);
