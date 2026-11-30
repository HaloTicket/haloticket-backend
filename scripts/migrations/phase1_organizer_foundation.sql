-- =============================================================================
-- HaloTicket Phase 1 Migration: Organizer Foundation (event_db)
-- Non-destructive, idempotent, preserves all existing event_organizers.id values.
-- Backfills ONLY unambiguous verified relationships.
-- Leaves blog_posts.organizer_id and payment/payout ownership untouched.
-- =============================================================================

BEGIN;

-- 1. Extend event_organizers (additive, nullable columns)
ALTER TABLE event_organizers
    ADD COLUMN IF NOT EXISTS slug VARCHAR(180),
    ADD COLUMN IF NOT EXISTS cover_image TEXT,
    ADD COLUMN IF NOT EXISTS contact_information TEXT,
    ADD COLUMN IF NOT EXISTS verification_status VARCHAR(32) DEFAULT 'UNVERIFIED';

UPDATE event_organizers
SET verification_status = 'UNVERIFIED'
WHERE verification_status IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uk_event_organizers_slug
    ON event_organizers (slug)
    WHERE slug IS NOT NULL;

-- 2. Extend events (additive, nullable columns)
ALTER TABLE events
    ADD COLUMN IF NOT EXISTS primary_organizer_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS created_by VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_events_primary_organizer
    ON events (primary_organizer_id);

CREATE INDEX IF NOT EXISTS idx_events_created_by
    ON events (created_by);

-- 3. Create organizer_members table
CREATE TABLE IF NOT EXISTS organizer_members (
    id VARCHAR(255) PRIMARY KEY,
    organizer_id VARCHAR(255) NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    role VARCHAR(32) NOT NULL,
    membership_status VARCHAR(32) NOT NULL,
    invited_by VARCHAR(255),
    joined_at TIMESTAMP,
    created_at TIMESTAMP,
    updated_at TIMESTAMP,
    CONSTRAINT uk_organizer_members_org_user UNIQUE (organizer_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_organizer_members_org
    ON organizer_members (organizer_id);

CREATE INDEX IF NOT EXISTS idx_organizer_members_user
    ON organizer_members (user_id);

CREATE INDEX IF NOT EXISTS idx_organizer_members_user_status
    ON organizer_members (user_id, membership_status);

-- 4. Deterministic slug backfill for event_organizers (preserves existing IDs)
WITH base_slugs AS (
    SELECT
        id,
        COALESCE(
            NULLIF(
                TRIM(BOTH '-' FROM REGEXP_REPLACE(
                    LOWER(
                        TRANSLATE(
                            COALESCE(name, ''),
                            'àáạảãâầấậẩẫăằắặẳẵèéẹẻẽêềếệểễìíịỉĩòóọỏõôồốộổỗơờớợởỡùúụủũưừứựửữỳýỵỷỹđÀÁẠẢÃÂẦẤẬẨẪĂẰẮẶẲẴÈÉẸẺẼÊỀẾỆỂỄÌÍỊỈĨÒÓỌỎÕÔỒỐỘỔỖƠỜỚỢỞỠÙÚỤỦŨƯỪỨỰỬỮỲÝỴỶỸĐ',
                            'aaaaaaaaaaaaaaaaaeeeeeeeeeeeiiiiiooooooooooooooooouuuuuuuuuuuyyyyydaaaaaaaaaaaaaaaaaeeeeeeeeeeeiiiiiooooooooooooooooouuuuuuuuuuuyyyyyd'
                        )
                    ),
                    '[^a-z0-9]+',
                    '-',
                    'g'
                )),
                ''
            ),
            'organizer'
        ) AS base_slug
    FROM event_organizers
    WHERE slug IS NULL
),
ranked_slugs AS (
    SELECT
        b.id,
        LEFT(b.base_slug, 120) AS clean_base,
        ROW_NUMBER() OVER (PARTITION BY LEFT(b.base_slug, 120) ORDER BY b.id) AS rn,
        EXISTS (SELECT 1 FROM event_organizers eo WHERE eo.slug = LEFT(b.base_slug, 120)) AS slug_taken
    FROM base_slugs b
)
UPDATE event_organizers eo
SET slug = CASE
    WHEN r.rn = 1 AND NOT r.slug_taken THEN r.clean_base
    ELSE LEFT(r.clean_base, 150) || '-' || LEFT(REPLACE(eo.id, '-', ''), 8)
END
FROM ranked_slugs r
WHERE eo.id = r.id
  AND eo.slug IS NULL;

-- 5. Unambiguous backfill for events.primary_organizer_id
-- Only backfill events that map to exactly ONE distinct organizer_id in event_organizer_mapping.
UPDATE events e
SET primary_organizer_id = single_org.organizer_id
FROM (
    SELECT event_id, MIN(organizer_id) AS organizer_id
    FROM event_organizer_mapping
    GROUP BY event_id
    HAVING COUNT(DISTINCT organizer_id) = 1
) single_org
WHERE e.id = single_org.event_id
  AND e.primary_organizer_id IS NULL;

-- 6. Unambiguous backfill for events.created_by
-- Only backfill events that have exactly ONE distinct OWNER user_id in staff_assignments.
UPDATE events e
SET created_by = single_owner.user_id
FROM (
    SELECT event_id, MIN(user_id) AS user_id
    FROM staff_assignments
    WHERE role = 'OWNER'
      AND user_id IS NOT NULL
      AND TRIM(user_id) <> ''
    GROUP BY event_id
    HAVING COUNT(DISTINCT user_id) = 1
) single_owner
WHERE e.id = single_owner.event_id
  AND e.created_by IS NULL;

-- 7. Unambiguous backfill for organizer_members
-- Only insert OWNER ACTIVE membership when o.user_id is present AND:
--   (a) all linked events have o.user_id as an ACTIVE OWNER in staff_assignments (and >= 1 linked event), OR
--   (b) organizer has 0 linked events (standalone profile owned by o.user_id).
INSERT INTO organizer_members (
    id,
    organizer_id,
    user_id,
    role,
    membership_status,
    invited_by,
    joined_at,
    created_at,
    updated_at
)
SELECT
    SUBSTRING(MD5(o.id || ':' || o.user_id) FROM 1 FOR 8) || '-' ||
    SUBSTRING(MD5(o.id || ':' || o.user_id) FROM 9 FOR 4) || '-' ||
    SUBSTRING(MD5(o.id || ':' || o.user_id) FROM 13 FOR 4) || '-' ||
    SUBSTRING(MD5(o.id || ':' || o.user_id) FROM 17 FOR 4) || '-' ||
    SUBSTRING(MD5(o.id || ':' || o.user_id) FROM 21 FOR 12) AS id,
    o.id AS organizer_id,
    o.user_id AS user_id,
    'OWNER' AS role,
    'ACTIVE' AS membership_status,
    o.user_id AS invited_by,
    COALESCE(o.created_at, NOW()) AS joined_at,
    NOW() AS created_at,
    NOW() AS updated_at
FROM event_organizers o
WHERE o.user_id IS NOT NULL
  AND TRIM(o.user_id) <> ''
  AND (
      NOT EXISTS (
          SELECT 1
          FROM event_organizer_mapping m
          WHERE m.organizer_id = o.id
      )
      OR NOT EXISTS (
          SELECT 1
          FROM event_organizer_mapping m
          WHERE m.organizer_id = o.id
            AND NOT EXISTS (
                SELECT 1
                FROM staff_assignments sa
                WHERE sa.event_id = m.event_id
                  AND sa.user_id = o.user_id
                  AND sa.role = 'OWNER'
                  AND sa.status = 'ACTIVE'
            )
      )
  )
ON CONFLICT (organizer_id, user_id) DO NOTHING;

COMMIT;

-- =============================================================================
-- Read-Only Reconciliation Audit Queries (run after migration to review gaps)
-- =============================================================================

-- [Audit 1] Events with 0 or >1 organizers in event_organizer_mapping (left with NULL primary_organizer_id)
-- SELECT e.id, e.title, COUNT(DISTINCT m.organizer_id) AS linked_organizer_count
-- FROM events e
-- LEFT JOIN event_organizer_mapping m ON m.event_id = e.id
-- GROUP BY e.id, e.title
-- HAVING COUNT(DISTINCT m.organizer_id) <> 1;

-- [Audit 2] Organizers skipped by organizer_members backfill (ambiguous ownership across linked events)
-- SELECT o.id, o.name, o.user_id AS profile_user_id, m.event_id
-- FROM event_organizers o
-- JOIN event_organizer_mapping m ON m.organizer_id = o.id
-- WHERE NOT EXISTS (
--     SELECT 1 FROM organizer_members om
--     WHERE om.organizer_id = o.id AND om.user_id = o.user_id
-- );

-- [Audit 3] Organizer blog posts missing explicit organizer_profile_id (legacy Blog access preserved)
-- SELECT bp.id, bp.slug, bp.author_id, bp.organizer_id, bp.organizer_profile_id
-- FROM blog_posts bp
-- WHERE bp.author_type = 'ORGANIZER'
--   AND bp.organizer_profile_id IS NULL;
