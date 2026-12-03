-- Áp dụng cho event_db. Giới hạn khởi tạo giữ nguyên phạm vi cấu hình cấp sự kiện hiện hành.
CREATE TABLE IF NOT EXISTS platform_transfer_policy (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    version BIGINT NOT NULL DEFAULT 0,
    resale_enabled BOOLEAN NOT NULL,
    min_resale_percent NUMERIC(7, 3) NOT NULL CHECK (min_resale_percent >= 0),
    max_resale_percent NUMERIC(7, 3) NOT NULL CHECK (max_resale_percent >= min_resale_percent),
    max_service_fee_percent NUMERIC(7, 3) NOT NULL CHECK (max_service_fee_percent BETWEEN 0 AND 100),
    gift_enabled BOOLEAN NOT NULL,
    require_gift_ekyc BOOLEAN NOT NULL,
    max_gift_count INTEGER NOT NULL CHECK (max_gift_count BETWEEN 0 AND 100),
    updated_at TIMESTAMPTZ,
    updated_by VARCHAR(255)
);

INSERT INTO platform_transfer_policy (id, version, resale_enabled, min_resale_percent, max_resale_percent,
    max_service_fee_percent, gift_enabled, require_gift_ekyc, max_gift_count)
VALUES (1, 0, TRUE, 0, 9999.999, 100, TRUE, FALSE, 0)
ON CONFLICT (id) DO NOTHING;
