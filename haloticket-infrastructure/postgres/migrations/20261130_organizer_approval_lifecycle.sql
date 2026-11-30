BEGIN;

ALTER TABLE events
    ADD COLUMN IF NOT EXISTS register_new_organizer BOOLEAN,
    ADD COLUMN IF NOT EXISTS draft_organizer_name VARCHAR(80),
    ADD COLUMN IF NOT EXISTS draft_organizer_info TEXT,
    ADD COLUMN IF NOT EXISTS draft_organizer_logo TEXT,
    ADD COLUMN IF NOT EXISTS draft_organizer_contact TEXT,
    ADD COLUMN IF NOT EXISTS draft_deleted_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS client_draft_key VARCHAR(36),
    ADD COLUMN IF NOT EXISTS draft_payout_data TEXT,
    ADD COLUMN IF NOT EXISTS moderation_history TEXT,
    ADD COLUMN IF NOT EXISTS draft_payout_synced BOOLEAN;

CREATE UNIQUE INDEX IF NOT EXISTS uk_events_creator_draft_key ON events (created_by, client_draft_key);

ALTER TABLE event_organizers
    ADD COLUMN IF NOT EXISTS registration_name_key VARCHAR(160);

CREATE UNIQUE INDEX IF NOT EXISTS uk_event_organizers_registration_name_key
    ON event_organizers (registration_name_key);

ALTER TABLE organizer_members
    ADD COLUMN IF NOT EXISTS invitation_id VARCHAR(36),
    ADD COLUMN IF NOT EXISTS invitation_email VARCHAR(255),
    ADD COLUMN IF NOT EXISTS invitation_sent_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS invitation_expires_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS invitation_status VARCHAR(16),
    ADD COLUMN IF NOT EXISTS invitation_message VARCHAR(500);

CREATE UNIQUE INDEX IF NOT EXISTS uk_organizer_members_invitation_id ON organizer_members (invitation_id);

ALTER TABLE staff_assignments ADD COLUMN IF NOT EXISTS organizer_scope_id VARCHAR(255);
CREATE INDEX IF NOT EXISTS idx_staff_assignments_organizer_user ON staff_assignments (organizer_scope_id, user_id);

ALTER TABLE blog_notification_outbox ADD COLUMN IF NOT EXISTS delivery_channel VARCHAR(32);

COMMIT;
