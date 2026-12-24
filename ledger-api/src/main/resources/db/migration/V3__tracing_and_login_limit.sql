-- The trace of the request that wrote the row, in the W3C format. The code that runs later continues it.
ALTER TABLE outbox ADD COLUMN traceparent text;
ALTER TABLE payouts ADD COLUMN traceparent text;

-- Attempts per username, also for names that do not exist, so that the answer does not tell which ones do.
CREATE TABLE login_attempts (
    username   text PRIMARY KEY,
    attempts   int NOT NULL,
    started_at timestamptz NOT NULL
);

-- For the newest payouts on the operations page.
CREATE INDEX payouts_created ON payouts (created_at);
