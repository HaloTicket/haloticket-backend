-- =============================================================================
-- HaloTicket Phase 1 Rollback: Organizer Foundation (event_db)
-- Drops additive schema elements introduced by phase1_organizer_foundation.sql.
-- Does not alter existing event_organizers rows, blog_posts, or financial tables.
-- =============================================================================

BEGIN;

DROP TABLE IF EXISTS organizer_members;

DROP INDEX IF EXISTS idx_events_created_by;
DROP INDEX IF EXISTS idx_events_primary_organizer;

ALTER TABLE events
    DROP COLUMN IF EXISTS created_by,
    DROP COLUMN IF EXISTS primary_organizer_id;

DROP INDEX IF EXISTS uk_event_organizers_slug;

ALTER TABLE event_organizers
    DROP COLUMN IF EXISTS verification_status,
    DROP COLUMN IF EXISTS contact_information,
    DROP COLUMN IF EXISTS cover_image,
    DROP COLUMN IF EXISTS slug;

COMMIT;
