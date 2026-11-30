\set ON_ERROR_STOP on
BEGIN READ ONLY;

WITH scoped_events AS (
    SELECT primary_organizer_id AS organizer_id, id AS event_id FROM events
    WHERE primary_organizer_id IS NOT NULL
    UNION
    SELECT organizer_id, event_id FROM event_organizer_mapping
)
SELECT o.id, o.slug, o.name,
       (NULLIF(btrim(o.name), '') IS NULL) AS missing_name,
       (NULLIF(btrim(o.description), '') IS NULL) AS missing_description,
       ARRAY(SELECT event_id FROM scoped_events WHERE organizer_id = o.id ORDER BY event_id) AS event_ids,
       (SELECT count(*) FROM organizer_members m WHERE m.organizer_id = o.id) AS member_count,
       (SELECT count(*) FROM blog_posts p WHERE p.organizer_profile_id = o.id) AS blog_links,
       (SELECT count(*) FROM scoped_events s JOIN events e ON e.id = s.event_id
        WHERE s.organizer_id = o.id AND (coalesce(e.event_approval_status, 'UNKNOWN') NOT IN ('DRAFT', 'PENDING', 'REJECTED')
            OR coalesce(e.event_status, 'UNKNOWN') NOT IN ('DRAFT', 'PENDING'))) AS published_or_ambiguous_events
FROM event_organizers o
WHERE coalesce(o.status, 'ACTIVE') <> 'REVOKED'
  AND (NULLIF(btrim(o.name), '') IS NULL OR NULLIF(btrim(o.description), '') IS NULL
       OR NOT EXISTS (SELECT 1 FROM scoped_events s JOIN events e ON e.id = s.event_id
            WHERE s.organizer_id = o.id AND e.event_status IN ('APPROVED','LIVE','COMPLETED','CANCELLED')))
ORDER BY o.id;

ROLLBACK;
