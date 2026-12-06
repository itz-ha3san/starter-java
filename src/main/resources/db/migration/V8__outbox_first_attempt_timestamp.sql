-- Track the first actual outbox dispatch separately from enqueue time.
-- Timeout logic must not expire S4 responses while a request is still waiting
-- in the local outbox queue.
ALTER TABLE outbox_messages
    ADD COLUMN IF NOT EXISTS first_attempted_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_outbox_s4_first_attempted
    ON outbox_messages (aggregate_id, first_attempted_at)
    WHERE topic = 'http.s4.risk-assessments'
      AND first_attempted_at IS NOT NULL;
