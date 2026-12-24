-- One row per account per transfer, copied from Kafka events. The ledger stays the source of truth.
CREATE TABLE statement_lines (
    account_id              uuid NOT NULL,
    -- Grows with every change to the account, so it orders the lines even when events arrive out of order.
    posting_id              bigint NOT NULL,
    transfer_id             uuid NOT NULL,
    owner_id                uuid NOT NULL,
    counterparty_account_id uuid NOT NULL,
    -- Whole rupiah. Negative means money left the account.
    amount                  bigint NOT NULL,
    balance_after           bigint NOT NULL,
    description             text NOT NULL,
    occurred_at             timestamptz NOT NULL,
    -- Makes a repeated event harmless.
    PRIMARY KEY (account_id, posting_id)
);
