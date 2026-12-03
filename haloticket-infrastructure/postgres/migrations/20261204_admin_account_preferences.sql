-- user_db
ALTER TABLE users ADD COLUMN IF NOT EXISTS admin_show_toasts boolean;
ALTER TABLE users ADD COLUMN IF NOT EXISTS admin_muted_toast_topics varchar(255);
ALTER TABLE users ADD COLUMN IF NOT EXISTS admin_setup_required boolean;
