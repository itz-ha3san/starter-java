SELECT topic, status, count(*)
FROM outbox_messages
WHERE status IN ('PENDING', 'PROCESSING')
GROUP BY topic, status
ORDER BY topic, status;
