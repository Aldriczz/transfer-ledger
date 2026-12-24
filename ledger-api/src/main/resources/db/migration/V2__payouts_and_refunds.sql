-- The owner of the ledger's own accounts. '!' is not a password hash, so nobody can log in as this customer.
INSERT INTO customers (id, username, password_hash)
VALUES ('ffffffff-ffff-4fff-bfff-000000000000', 'system', '!');

-- Every payout touches these two rows. Locks are taken in the order of the id, and these ids sort last,
-- so the busy rows are locked for the shortest time. Neither may go negative: only reserved money is paid out.
INSERT INTO accounts (id, owner_id, name)
VALUES ('ffffffff-ffff-4fff-bfff-000000000001', 'ffffffff-ffff-4fff-bfff-000000000000', 'Payouts in transit'),
       ('ffffffff-ffff-4fff-bfff-000000000002', 'ffffffff-ffff-4fff-bfff-000000000000', 'Paid out through the bank');

ALTER TABLE transfers
    ADD COLUMN kind text NOT NULL DEFAULT 'TRANSFER' CHECK (kind IN ('TRANSFER', 'REFUND', 'PAYOUT')),
    ADD COLUMN refund_of uuid REFERENCES transfers (id),
    ADD CONSTRAINT refund_names_its_payment CHECK ((kind = 'REFUND') = (refund_of IS NOT NULL));
CREATE INDEX transfers_refund_of ON transfers (refund_of) WHERE refund_of IS NOT NULL;

CREATE TABLE payouts (
    -- The id of the transfer that reserved the money. The bank gets it as the key of the payment.
    id                 uuid PRIMARY KEY REFERENCES transfers (id),
    bank_code          text NOT NULL,
    account_number     text NOT NULL,
    amount             bigint NOT NULL CHECK (amount > 0),
    -- SUBMITTED is saved before the first call: from then on the bank may know about the payout.
    state              text NOT NULL DEFAULT 'RESERVED' CHECK (state IN ('RESERVED', 'SUBMITTED', 'PAID', 'FAILED')),
    -- The transfer that settled the payout or gave the money back.
    finish_transfer_id uuid UNIQUE REFERENCES transfers (id),
    attempts           int NOT NULL DEFAULT 0,
    next_attempt_at    timestamptz NOT NULL DEFAULT now(),
    -- A worker owns the payout until this moment. After a crash it simply runs out.
    claimed_until      timestamptz,
    last_problem       text,
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT final_payout_has_its_transfer CHECK ((state IN ('PAID', 'FAILED')) = (finish_transfer_id IS NOT NULL))
);
CREATE INDEX payouts_open ON payouts (next_attempt_at) WHERE state IN ('RESERVED', 'SUBMITTED');
