-- Run with psql as the PostgreSQL administrator on the HaloTicket cluster.
-- Apply 01 and 02 first. Pass a new password with -v stats_password=... .
-- The PostgreSQL databases share one cluster. The FDW connects over its loopback address.
\set ON_ERROR_STOP on
\connect event_db

SELECT NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ai_admin_stats_ro') AS create_role \gset
\if :create_role
    CREATE ROLE ai_admin_stats_ro LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOINHERIT CONNECTION LIMIT 8;
\endif
ALTER ROLE ai_admin_stats_ro PASSWORD :'stats_password';
ALTER ROLE ai_admin_stats_ro SET default_transaction_read_only = on;
ALTER ROLE ai_admin_stats_ro SET statement_timeout = '5s';

\connect user_db
CREATE SCHEMA IF NOT EXISTS ai_admin_stats;
CREATE OR REPLACE VIEW ai_admin_stats.user_signups_daily AS
    SELECT created_at::date AS day, count(*) AS user_count
    FROM public.users WHERE created_at IS NOT NULL GROUP BY 1;
GRANT CONNECT ON DATABASE user_db TO ai_admin_stats_ro;
GRANT USAGE ON SCHEMA ai_admin_stats TO ai_admin_stats_ro;
GRANT SELECT ON ai_admin_stats.user_signups_daily TO ai_admin_stats_ro;

\connect payment_db
CREATE SCHEMA IF NOT EXISTS ai_admin_stats;
CREATE OR REPLACE VIEW ai_admin_stats.payment_attempts_daily AS
    SELECT created_at::date AS day, status::text AS status, count(*) AS payment_count
    FROM public.payments WHERE created_at IS NOT NULL GROUP BY 1, 2;
CREATE OR REPLACE VIEW ai_admin_stats.payout_requests_daily AS
    SELECT created_at::date AS day, status::text AS status, count(*) AS payout_count
    FROM public.payouts WHERE created_at IS NOT NULL GROUP BY 1, 2;
GRANT CONNECT ON DATABASE payment_db TO ai_admin_stats_ro;
GRANT USAGE ON SCHEMA ai_admin_stats TO ai_admin_stats_ro;
GRANT SELECT ON ai_admin_stats.payment_attempts_daily, ai_admin_stats.payout_requests_daily TO ai_admin_stats_ro;

\connect event_db
BEGIN;
CREATE EXTENSION IF NOT EXISTS postgres_fdw;
CREATE SCHEMA IF NOT EXISTS ai_admin_stats_bridge;
CREATE SERVER IF NOT EXISTS ai_admin_users_db
    FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '127.0.0.1', dbname 'user_db', connect_timeout '3');
CREATE SERVER IF NOT EXISTS ai_admin_payments_db
    FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '127.0.0.1', dbname 'payment_db', connect_timeout '3');
CREATE USER MAPPING IF NOT EXISTS FOR CURRENT_USER SERVER ai_admin_users_db
    OPTIONS (user 'ai_admin_stats_ro', password :'stats_password');
ALTER USER MAPPING FOR CURRENT_USER SERVER ai_admin_users_db OPTIONS (SET password :'stats_password');
CREATE USER MAPPING IF NOT EXISTS FOR CURRENT_USER SERVER ai_admin_payments_db
    OPTIONS (user 'ai_admin_stats_ro', password :'stats_password');
ALTER USER MAPPING FOR CURRENT_USER SERVER ai_admin_payments_db OPTIONS (SET password :'stats_password');

CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.user_signups_daily (day date, user_count bigint)
    SERVER ai_admin_users_db OPTIONS (schema_name 'ai_admin_stats', table_name 'user_signups_daily');
CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.payment_attempts_daily (day date, status text, payment_count bigint)
    SERVER ai_admin_payments_db OPTIONS (schema_name 'ai_admin_stats', table_name 'payment_attempts_daily');
CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.payout_requests_daily (day date, status text, payout_count bigint)
    SERVER ai_admin_payments_db OPTIONS (schema_name 'ai_admin_stats', table_name 'payout_requests_daily');

CREATE OR REPLACE VIEW ai_analytics.v_user_signups_daily WITH (security_barrier = true) AS
    SELECT day, user_count FROM ai_admin_stats_bridge.user_signups_daily;
CREATE OR REPLACE VIEW ai_analytics.v_payment_attempts_daily WITH (security_barrier = true) AS
    SELECT day, status, payment_count FROM ai_admin_stats_bridge.payment_attempts_daily;
CREATE OR REPLACE VIEW ai_analytics.v_payout_requests_daily WITH (security_barrier = true) AS
    SELECT day, status, payout_count FROM ai_admin_stats_bridge.payout_requests_daily;

COMMENT ON VIEW ai_analytics.v_user_signups_daily IS 'Number of application user accounts created each day. No user identities.';
COMMENT ON VIEW ai_analytics.v_payment_attempts_daily IS 'Payment attempts per creation day and current status. SUCCESS is successful. For a success percentage, divide the sum of SUCCESS attempts by the sum of all attempts in the same chosen period. This is per attempt, not per order.';
COMMENT ON VIEW ai_analytics.v_payout_requests_daily IS 'Number of payout requests per creation day and current status. No bank details, account details, or organizer identities.';

GRANT SELECT ON ai_analytics.v_user_signups_daily, ai_analytics.v_payment_attempts_daily,
    ai_analytics.v_payout_requests_daily TO ai_readonly;
COMMIT;
