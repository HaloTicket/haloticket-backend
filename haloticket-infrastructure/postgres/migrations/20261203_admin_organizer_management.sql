BEGIN;

ALTER TABLE event_organizers ADD COLUMN IF NOT EXISTS last_suspended_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE events ADD COLUMN IF NOT EXISTS sales_authorized_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE event_organizers DROP CONSTRAINT IF EXISTS event_organizers_status_check;
ALTER TABLE event_organizers ADD CONSTRAINT event_organizers_status_check
    CHECK (status IN ('ACTIVE', 'REVOKED', 'SUSPENDED'));

CREATE TABLE IF NOT EXISTS organizer_moderation_entries (
    id VARCHAR(255) PRIMARY KEY,
    organizer_id VARCHAR(255) NOT NULL,
    actor_id VARCHAR(255) NOT NULL,
    status VARCHAR(255) NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED', 'SUSPENDED')),
    reason VARCHAR(2000) NOT NULL,
    created_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_organizer_moderation_history
    ON organizer_moderation_entries (organizer_id, created_at);

COMMIT;
