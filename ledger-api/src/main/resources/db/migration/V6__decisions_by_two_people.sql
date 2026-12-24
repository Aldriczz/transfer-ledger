-- When the bank gives no answer, two people decide. Both tables only grow, like the rest of the history.
CREATE TABLE payout_proposals (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payout_id   uuid NOT NULL REFERENCES payouts (id),
    outcome     text NOT NULL CHECK (outcome IN ('PAID', 'FAILED')),
    reason      text NOT NULL,
    proposed_by uuid NOT NULL REFERENCES customers (id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    -- Only so that the foreign key below can use both columns.
    UNIQUE (id, proposed_by)
);
CREATE INDEX payout_proposals_payout ON payout_proposals (payout_id);

CREATE TABLE payout_reviews (
    -- One review for each proposal.
    proposal_id bigint PRIMARY KEY,
    -- A copy, because a check can only see its own row. The foreign key makes sure that it is true.
    proposed_by uuid NOT NULL,
    reviewed_by uuid NOT NULL REFERENCES customers (id),
    approved    boolean NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (proposal_id, proposed_by) REFERENCES payout_proposals (id, proposed_by),
    -- Nobody approves his own proposal. Taking it back is allowed.
    CONSTRAINT approval_needs_a_second_person CHECK (NOT approved OR reviewed_by <> proposed_by)
);

CREATE TRIGGER payout_proposals_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON payout_proposals
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER payout_reviews_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON payout_reviews
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

ALTER TABLE payouts
    -- The approved proposal that ended this payout. Null when the bank answered.
    ADD COLUMN decision_id bigint REFERENCES payout_reviews (proposal_id),
    -- What the bank said after people had decided. It is still asked until it says something final.
    ADD COLUMN bank_answer text CHECK (bank_answer IN ('PAID', 'REJECTED')),
    ADD COLUMN bank_answered_at timestamptz,
    -- The transfer that repaired the books because the bank said the opposite.
    ADD COLUMN correction_id uuid UNIQUE REFERENCES transfers (id),
    ADD CONSTRAINT correction_needs_a_decision_and_an_answer
        CHECK (correction_id IS NULL OR (decision_id IS NOT NULL AND bank_answer IS NOT NULL));

-- Exactly the condition of the workers' query, so that PostgreSQL can use the index for it.
CREATE INDEX payouts_to_ask ON payouts (next_attempt_at)
    WHERE state IN ('RESERVED', 'SUBMITTED') OR (decision_id IS NOT NULL AND bank_answer IS NULL);

-- Money that a customer has twice: people gave it back, and later the bank paid after all. The balance goes
-- below zero by what somebody has to get back.
INSERT INTO accounts (id, owner_id, name, may_go_negative)
VALUES ('ffffffff-ffff-4fff-bfff-000000000003', 'ffffffff-ffff-4fff-bfff-000000000000', 'Missing after late payments', true);

GRANT SELECT, INSERT ON payout_proposals, payout_reviews TO ledger_service;
GRANT UPDATE (decision_id, bank_answer, bank_answered_at, correction_id) ON payouts TO ledger_service;
