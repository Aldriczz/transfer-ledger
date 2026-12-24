-- When the bank first ended with a smaller number than before. Lines may be missing since then, also after its numbers
-- have passed ours again. So this stays until an operator has cleared it.
ALTER TABLE bank_statement_reading ADD COLUMN restarted_at timestamptz;
GRANT UPDATE (restarted_at) ON bank_statement_reading TO ledger_service;
