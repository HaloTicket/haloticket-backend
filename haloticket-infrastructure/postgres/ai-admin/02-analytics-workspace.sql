-- Run on ai_ops after 01-ai-admin-schema.sql as the database owner.
BEGIN;

CREATE TABLE IF NOT EXISTS ai_admin_analytics_queries (
    id         uuid PRIMARY KEY,
    admin_sub  text NOT NULL,
    question   text NOT NULL,
    result     jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ai_admin_analytics_queries_owner_idx
    ON ai_admin_analytics_queries (admin_sub, created_at DESC, id DESC);

ALTER TABLE ai_admin_pins ADD COLUMN IF NOT EXISTS analysis_result jsonb;
ALTER TABLE ai_admin_pins ADD COLUMN IF NOT EXISTS analysis_at timestamptz;
ALTER TABLE ai_admin_pins ADD COLUMN IF NOT EXISTS updated_at timestamptz;

CREATE TABLE IF NOT EXISTS ai_admin_analytics_actions (
    action_id  text PRIMARY KEY,
    admin_sub  text NOT NULL,
    alert_id   text NOT NULL,
    preview    jsonb NOT NULL,
    status     text NOT NULL CHECK (status IN ('processing', 'resolved', 'manual', 'failed')),
    outcome    jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ai_admin_analytics_actions_alert_idx
    ON ai_admin_analytics_actions (alert_id, created_at DESC);
CREATE INDEX IF NOT EXISTS ai_admin_analytics_actions_owner_idx
    ON ai_admin_analytics_actions (admin_sub, updated_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS ai_admin_analytics_actions_processing_idx
    ON ai_admin_analytics_actions (alert_id) WHERE status = 'processing';

GRANT SELECT, INSERT, DELETE ON ai_admin_analytics_queries TO ai_admin_rw;
GRANT SELECT, INSERT, UPDATE ON ai_admin_analytics_actions TO ai_admin_rw;
COMMIT;
