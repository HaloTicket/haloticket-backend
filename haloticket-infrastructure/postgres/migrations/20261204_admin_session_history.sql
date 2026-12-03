-- user_db
ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS started_at timestamptz;
ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS last_access timestamptz;
ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS masked_address varchar(64);
ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS applications varchar(512);
