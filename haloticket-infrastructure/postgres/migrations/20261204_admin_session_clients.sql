-- user_db
CREATE TABLE IF NOT EXISTS admin_session_clients (
    user_subject varchar(255) NOT NULL,
    session_id varchar(255) NOT NULL,
    device varchar(64),
    browser varchar(64),
    observed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_subject, session_id)
);
