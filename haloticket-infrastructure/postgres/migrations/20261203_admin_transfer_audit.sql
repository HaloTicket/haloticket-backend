-- Áp dụng cho marketplace_db. Giữ nguyên các lượt chuyển nhượng và giao dịch đã có.
CREATE TABLE IF NOT EXISTS marketplace_admin_transfer_audit (
    id varchar(255) PRIMARY KEY,
    target_type varchar(255) NOT NULL,
    target_id varchar(255) NOT NULL,
    action varchar(255) NOT NULL,
    reason varchar(1000) NOT NULL,
    actor_id varchar(255) NOT NULL,
    recorded_at timestamptz NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_marketplace_admin_transfer_audit_target
    ON marketplace_admin_transfer_audit (target_type, target_id, recorded_at);
