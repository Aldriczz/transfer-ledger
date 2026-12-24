CREATE TABLE customers (
    id            uuid PRIMARY KEY,
    username      text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    is_operator   boolean NOT NULL DEFAULT false
);

-- All amounts are whole rupiah in bigint columns.
CREATE TABLE accounts (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id         uuid NOT NULL REFERENCES customers (id),
    name             text NOT NULL,
    balance          bigint NOT NULL DEFAULT 0,
    -- True only for the funding account, which stands for the world outside this ledger.
    -- Its negative balance equals the money that was put in.
    may_go_negative  boolean NOT NULL DEFAULT false,
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT balance_not_negative CHECK (may_go_negative OR balance >= 0)
);
CREATE INDEX accounts_owner ON accounts (owner_id);

CREATE TABLE transfers (
    id              uuid PRIMARY KEY,
    requested_by    uuid NOT NULL REFERENCES customers (id),
    idempotency_key text NOT NULL,
    from_account_id uuid NOT NULL REFERENCES accounts (id),
    to_account_id   uuid NOT NULL REFERENCES accounts (id),
    amount          bigint NOT NULL CHECK (amount > 0),
    description     text NOT NULL,
    status          text NOT NULL CHECK (status IN ('COMPLETED', 'DECLINED')),
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT one_transfer_per_key UNIQUE (requested_by, idempotency_key),
    CHECK (from_account_id <> to_account_id)
);

-- Double entry: each completed transfer has one negative and one positive row.
CREATE TABLE postings (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id uuid NOT NULL REFERENCES transfers (id),
    account_id  uuid NOT NULL REFERENCES accounts (id),
    amount      bigint NOT NULL CHECK (amount <> 0),
    created_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (transfer_id, account_id)
);
CREATE INDEX postings_account ON postings (account_id, id);

-- History is append-only. A mistake is corrected with a new transfer in the other direction.
CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'rows in % cannot be changed or deleted', TG_TABLE_NAME;
END
$$;
CREATE TRIGGER postings_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER transfers_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON transfers
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

CREATE TABLE outbox (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id  uuid NOT NULL,
    payload      text NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
-- Holds only the rows still to send, so the publisher's query stays fast as the table grows.
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
