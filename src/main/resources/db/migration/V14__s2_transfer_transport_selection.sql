-- Immutable per-transfer selection of the financial S2 transport.
-- Historical transfers stay on Kafka; new transfers select exactly once at Hold start.
CREATE TABLE IF NOT EXISTS s2_transfer_transport (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id) ON DELETE RESTRICT,
    transport VARCHAR(8) NOT NULL CHECK (transport IN ('KAFKA', 'REST')),
    selected_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO s2_transfer_transport (transfer_id, transport)
SELECT id, 'KAFKA'
  FROM transfers
ON CONFLICT (transfer_id) DO NOTHING;

CREATE INDEX IF NOT EXISTS idx_s2_transfer_transport_mode
    ON s2_transfer_transport (transport, selected_at, transfer_id);
