-- =============================================================================
-- HaloTicket Phase 2 Rollback: Ticket Check-in Attendance Snapshot (ticket_db)
-- =============================================================================

BEGIN;

DROP INDEX IF EXISTS idx_checkins_user_status;
DROP INDEX IF EXISTS idx_checkins_event_user;

ALTER TABLE checkins
    DROP COLUMN IF EXISTS showtime_id,
    DROP COLUMN IF EXISTS checked_in_user_id;

COMMIT;
