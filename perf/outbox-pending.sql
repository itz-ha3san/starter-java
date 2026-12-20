-- Count all durable outbound work that has not been published yet.
-- Used only by the local/CI performance harness to avoid resetting data while
-- the transactional outbox is still dispatching requests from the prior run.
SELECT COUNT(*)
FROM outbox_messages
WHERE status IN ('PENDING', 'PROCESSING');
