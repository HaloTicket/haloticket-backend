-- =============================================================================
-- HaloTicket Phase 2 Migration: Ticket Check-in Attendance Snapshot (ticket_db)
-- Additive columns on checkins so attendance records preserve the actual
-- attendee userId and showtimeId at check-in time.
-- =============================================================================

BEGIN;

ALTER TABLE checkins
    ADD COLUMN IF NOT EXISTS checked_in_user_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS showtime_id VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_checkins_event_user
    ON checkins (event_id, checked_in_user_id);

CREATE INDEX IF NOT EXISTS idx_checkins_user_status
    ON checkins (checked_in_user_id, status);

-- Safe backfill for existing valid checkins where ticket has a single current owner
UPDATE checkins c
SET checked_in_user_id = t.owner_id,
    showtime_id = COALESCE(t.showtime_id, tt.showtime_id)
FROM tickets t
LEFT JOIN ticket_types tt ON tt.id = t.ticket_type_id
WHERE c.ticket_id = t.id
  AND c.checked_in_user_id IS NULL;

COMMIT;
