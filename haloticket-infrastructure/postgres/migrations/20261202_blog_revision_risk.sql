-- Apply to event_db after 20261127_blog_module.sql.
-- Keep one queue/summary row and one durable row per outbound attempt.
BEGIN;

CREATE TABLE IF NOT EXISTS blog_revision_risks (
    revision_id        VARCHAR(255) PRIMARY KEY,
    post_id            VARCHAR(255) NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    due_at             TIMESTAMP WITH TIME ZONE,
    requested_by       VARCHAR(255) NOT NULL,
    scan_input         TEXT         NOT NULL,
    attempt_number     INTEGER      NOT NULL,
    attempts_in_run    INTEGER      NOT NULL,
    assessment_attempt INTEGER,
    risk_level         VARCHAR(16),
    risk_score         INTEGER,
    complete           BOOLEAN,
    assessed_at        TIMESTAMP WITH TIME ZONE,
    ruleset_version    VARCHAR(100),
    error_code         VARCHAR(64),
    high_notified      BOOLEAN      NOT NULL,
    CONSTRAINT fk_blog_risk_revision FOREIGN KEY (revision_id) REFERENCES blog_post_revisions (id) ON DELETE CASCADE,
    CONSTRAINT fk_blog_risk_post FOREIGN KEY (post_id) REFERENCES blog_posts (id),
    CONSTRAINT ck_blog_risk_status CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETE', 'FAILED')),
    CONSTRAINT ck_blog_risk_due CHECK ((status IN ('QUEUED', 'RUNNING')) = (due_at IS NOT NULL)),
    CONSTRAINT ck_blog_risk_level CHECK (risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_blog_risk_score CHECK (risk_score BETWEEN 0 AND 100)
);

CREATE INDEX IF NOT EXISTS idx_blog_risk_due ON blog_revision_risks (status, due_at);
CREATE INDEX IF NOT EXISTS idx_blog_risk_level_score ON blog_revision_risks (risk_level, risk_score);

CREATE TABLE IF NOT EXISTS blog_risk_attempts (
    id             VARCHAR(255) PRIMARY KEY,
    revision_id    VARCHAR(255) NOT NULL,
    attempt_number INTEGER      NOT NULL,
    requested_by   VARCHAR(255) NOT NULL,
    scan_input     TEXT         NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    started_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    finished_at    TIMESTAMP WITH TIME ZONE,
    result_json    TEXT,
    error_code     VARCHAR(64),
    CONSTRAINT fk_blog_risk_attempt_revision FOREIGN KEY (revision_id) REFERENCES blog_revision_risks (revision_id) ON DELETE CASCADE,
    CONSTRAINT uk_blog_risk_attempt UNIQUE (revision_id, attempt_number),
    CONSTRAINT ck_blog_risk_attempt_status CHECK (status IN ('RUNNING', 'COMPLETE', 'FAILED'))
);

ALTER TABLE blog_moderation_logs
    ADD COLUMN IF NOT EXISTS risk_level VARCHAR(16),
    ADD COLUMN IF NOT EXISTS risk_score INTEGER,
    ADD COLUMN IF NOT EXISTS ruleset_version VARCHAR(100),
    ADD COLUMN IF NOT EXISTS risk_attempt INTEGER,
    ADD COLUMN IF NOT EXISTS error_code VARCHAR(64),
    ADD COLUMN IF NOT EXISTS override_reason TEXT;

-- Hibernate can generate this enum constraint on an existing database.
ALTER TABLE blog_moderation_logs DROP CONSTRAINT IF EXISTS blog_moderation_logs_action_check;
ALTER TABLE blog_moderation_logs DROP CONSTRAINT IF EXISTS ck_blog_moderation_log_action;
ALTER TABLE blog_moderation_logs ADD CONSTRAINT ck_blog_moderation_log_action CHECK (action IN (
    'CREATE', 'SUBMIT', 'WITHDRAW', 'APPROVE', 'REJECT', 'PUBLISH', 'UNPUBLISH', 'ARCHIVE', 'RESTORE',
    'FEATURE', 'UNFEATURE', 'DETACH_TERMS', 'RISK_QUEUED', 'RISK_STARTED', 'RISK_COMPLETED', 'RISK_RECHECKED', 'RISK_FAILED'
));

COMMIT;
