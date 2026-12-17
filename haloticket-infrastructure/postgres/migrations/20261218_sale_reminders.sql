\connect event_db
CREATE TABLE IF NOT EXISTS sale_reminders (
    id varchar(255) PRIMARY KEY,
    event_id varchar(255) NOT NULL,
    user_id varchar(255) NOT NULL,
    opens_at timestamptz NOT NULL,
    check_at timestamptz NOT NULL,
    warned boolean NOT NULL DEFAULT false
);
CREATE INDEX IF NOT EXISTS idx_sale_due ON sale_reminders (check_at);

\connect ticket_db
ALTER TABLE ticket_types
    ADD COLUMN IF NOT EXISTS start_sale_date timestamp,
    ADD COLUMN IF NOT EXISTS end_sale_date timestamp;
