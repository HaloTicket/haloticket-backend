-- Run on event_db after a restore rehearsal and a separate cross-database review of
-- ticket, booking, payment and user records. Use one reviewed ID per invocation.
-- psql -v organizer_id=... -v reviewed=1 -f quarantine_organizer_autosave.sql
\set ON_ERROR_STOP on
\if :{?organizer_id}
\else
    \echo Required psql variable organizer_id is missing
    \quit
\endif

BEGIN;
SELECT id FROM event_organizers WHERE id = :'organizer_id' FOR UPDATE;

CREATE TEMP TABLE autosave_candidate ON COMMIT DROP AS
WITH linked AS (
    SELECT id AS event_id FROM events WHERE primary_organizer_id = :'organizer_id'
    UNION SELECT event_id FROM event_organizer_mapping WHERE organizer_id = :'organizer_id'
)
SELECT o.id FROM event_organizers o
WHERE o.id = :'organizer_id' AND coalesce(o.status, 'ACTIVE') <> 'REVOKED'
  AND o.verification_status = 'UNVERIFIED'
  AND NOT EXISTS (SELECT 1 FROM blog_posts p WHERE p.organizer_profile_id = o.id OR p.organizer_id = o.user_id)
  AND EXISTS (SELECT 1 FROM linked)
  AND NOT EXISTS (
      SELECT 1 FROM linked l JOIN events e ON e.id = l.event_id
      WHERE e.created_by IS DISTINCT FROM o.user_id
         OR coalesce(e.event_approval_status, 'UNKNOWN') NOT IN ('DRAFT', 'PENDING', 'REJECTED')
         OR coalesce(e.event_status, 'UNKNOWN') NOT IN ('DRAFT', 'PENDING')
         OR (e.primary_organizer_id IS NOT NULL AND e.primary_organizer_id <> o.id)
         OR EXISTS (SELECT 1 FROM event_organizer_mapping other WHERE other.event_id = e.id AND other.organizer_id <> o.id)
  )
  AND NOT EXISTS (SELECT 1 FROM organizer_members m WHERE m.organizer_id = o.id
                      AND (m.user_id <> o.user_id OR m.role <> 'OWNER'));
SELECT id AS reviewed_candidate FROM autosave_candidate;

\if :{?reviewed}
  \if :reviewed
    WITH linked AS (
        SELECT id AS event_id FROM events WHERE primary_organizer_id = :'organizer_id'
        UNION SELECT event_id FROM event_organizer_mapping WHERE organizer_id = :'organizer_id'
    )
    UPDATE events e SET register_new_organizer = true, primary_organizer_id = NULL,
         draft_organizer_name = left(o.name, 80), draft_organizer_info = o.description,
         draft_organizer_logo = o.avatar_url, draft_organizer_contact = o.contact_information,
         event_status = 'DRAFT', event_approval_status = 'DRAFT'
    FROM linked l, event_organizers o JOIN autosave_candidate c ON c.id = o.id
    WHERE e.id = l.event_id;

    DELETE FROM event_organizer_mapping m USING autosave_candidate c WHERE m.organizer_id = c.id;
    UPDATE organizer_members m SET membership_status = 'REVOKED' FROM autosave_candidate c WHERE m.organizer_id = c.id;
    UPDATE event_organizers o SET status = 'REVOKED' FROM autosave_candidate c WHERE o.id = c.id;
    COMMIT;
  \else
    ROLLBACK;
  \endif
\else
  ROLLBACK;
\endif
