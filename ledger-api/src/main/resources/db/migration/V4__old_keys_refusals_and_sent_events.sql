ALTER TABLE payouts
    -- The bank knows the key since this moment at the earliest, and may forget it some time later.
    ADD COLUMN first_attempt_at timestamptz,
    -- The last answer was clear, but repeating the request cannot help.
    ADD COLUMN needs_person boolean NOT NULL DEFAULT false;
UPDATE payouts SET first_attempt_at = created_at WHERE attempts > 0;

-- For deleting old sent events. The other partial index holds only the waiting ones.
CREATE INDEX outbox_published ON outbox (published_at) WHERE published_at IS NOT NULL;
