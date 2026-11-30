BEGIN;

ALTER TABLE event_organizers
    ADD COLUMN IF NOT EXISTS profile_kind varchar(16);

COMMIT;
