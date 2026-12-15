-- Pin every transfer to one S2 transport for its complete Saga lifecycle.
-- Existing transfers are grandfathered onto Kafka so a rollout cannot move an
-- already-running Saga to REST after the migration is deployed.
CREATE TABLE IF NOT EXISTS s2_transfer_transport (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id) ON DELETE RESTRICT,
    transport VARCHAR(8) NOT NULL
        CHECK (transport IN ('KAFKA', 'REST')),
    selected_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO s2_transfer_transport (transfer_id, transport)
SELECT id, 'KAFKA'
  FROM transfers
ON CONFLICT (transfer_id) DO NOTHING;

CREATE INDEX IF NOT EXISTS idx_s2_transfer_transport_rest_recovery
    ON s2_transfer_transport (transport, selected_at)
    WHERE transport = 'REST';
