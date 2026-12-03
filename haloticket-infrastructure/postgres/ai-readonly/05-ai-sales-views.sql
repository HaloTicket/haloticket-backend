-- Apply after 03-ai-organizer-scope.sql and 04-ai-admin-aggregates.sql.
-- Supply the same stats_password used by 04. Only aggregate sales and catalog data cross databases.
\set ON_ERROR_STOP on
\connect booking_db
BEGIN;
CREATE SCHEMA IF NOT EXISTS ai_admin_stats;
CREATE OR REPLACE VIEW ai_admin_stats.booking_summary_daily AS
    SELECT event_id, created_at::date AS booking_date, status::text AS status,
           count(*) AS bookings_count, coalesce(sum(total_amount), 0) AS total_amount,
           coalesce(sum(discount_amount), 0) AS discount_amount
    FROM public.bookings
    GROUP BY 1, 2, 3;
GRANT USAGE ON SCHEMA ai_admin_stats TO ai_admin_stats_ro;
GRANT CONNECT ON DATABASE booking_db TO ai_admin_stats_ro;
GRANT SELECT ON ai_admin_stats.booking_summary_daily TO ai_admin_stats_ro;
COMMIT;

\connect ticket_db
BEGIN;
CREATE SCHEMA IF NOT EXISTS ai_admin_stats;
CREATE OR REPLACE VIEW ai_admin_stats.ticket_types AS
    SELECT id AS ticket_type_id, event_id, showtime_id, name, price,
           initial_quantity AS quantity_initial, total_quantity AS quantity_remaining,
           ticket_type_status AS status, is_free, min_per_order, max_per_order
    FROM public.ticket_types;
CREATE OR REPLACE VIEW ai_admin_stats.ticket_sales_daily AS
    SELECT event_id, ticket_type_id, coalesce(issued_at, created_at)::date AS sale_date,
           count(*) AS tickets_sold, count(*) FILTER (WHERE status = 'USED') AS tickets_checked_in,
           coalesce(sum(purchase_price), 0) AS revenue
    FROM public.tickets
    WHERE status <> 'REVOKED' AND (acquisition_type IS NULL OR acquisition_type = 'PRIMARY')
    GROUP BY 1, 2, 3;
GRANT USAGE ON SCHEMA ai_admin_stats TO ai_admin_stats_ro;
GRANT CONNECT ON DATABASE ticket_db TO ai_admin_stats_ro;
GRANT SELECT ON ai_admin_stats.ticket_types, ai_admin_stats.ticket_sales_daily TO ai_admin_stats_ro;
COMMIT;

\connect event_db
BEGIN;
CREATE SERVER IF NOT EXISTS ai_stats_booking_db
    FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '127.0.0.1', dbname 'booking_db', connect_timeout '3');
CREATE SERVER IF NOT EXISTS ai_stats_ticket_db
    FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host '127.0.0.1', dbname 'ticket_db', connect_timeout '3');
CREATE USER MAPPING IF NOT EXISTS FOR CURRENT_USER SERVER ai_stats_booking_db
    OPTIONS (user 'ai_admin_stats_ro', password :'stats_password');
ALTER USER MAPPING FOR CURRENT_USER SERVER ai_stats_booking_db OPTIONS (SET password :'stats_password');
CREATE USER MAPPING IF NOT EXISTS FOR CURRENT_USER SERVER ai_stats_ticket_db
    OPTIONS (user 'ai_admin_stats_ro', password :'stats_password');
ALTER USER MAPPING FOR CURRENT_USER SERVER ai_stats_ticket_db OPTIONS (SET password :'stats_password');

CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.booking_summary_daily (
    event_id varchar(255), booking_date date, status text, bookings_count bigint,
    total_amount double precision, discount_amount double precision
) SERVER ai_stats_booking_db OPTIONS (schema_name 'ai_admin_stats');
CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.ticket_types (
    ticket_type_id varchar(255), event_id varchar(255), showtime_id varchar(255), name varchar(255),
    price double precision, quantity_initial integer, quantity_remaining integer, status varchar(255),
    is_free boolean, min_per_order integer, max_per_order integer
) SERVER ai_stats_ticket_db OPTIONS (schema_name 'ai_admin_stats');
CREATE FOREIGN TABLE IF NOT EXISTS ai_admin_stats_bridge.ticket_sales_daily (
    event_id varchar(255), ticket_type_id varchar(255), sale_date date, tickets_sold bigint,
    tickets_checked_in bigint, revenue numeric
) SERVER ai_stats_ticket_db OPTIONS (schema_name 'ai_admin_stats');

CREATE OR REPLACE VIEW ai_analytics.v_booking_summary_daily WITH (security_barrier = true) AS
    SELECT event_id, booking_date, status::varchar(255) AS status, bookings_count, total_amount, discount_amount
    FROM ai_admin_stats_bridge.booking_summary_daily
    WHERE ai_analytics.in_scope(event_id);
CREATE OR REPLACE VIEW ai_analytics.v_ticket_types WITH (security_barrier = true) AS
    SELECT ticket_type_id, event_id, showtime_id, name, price, quantity_initial,
           quantity_remaining, status, is_free, min_per_order, max_per_order
    FROM ai_admin_stats_bridge.ticket_types
    WHERE ai_analytics.in_scope(event_id);
CREATE OR REPLACE VIEW ai_analytics.v_ticket_sales_daily WITH (security_barrier = true) AS
    SELECT event_id, ticket_type_id, sale_date, tickets_sold, tickets_checked_in, revenue
    FROM ai_admin_stats_bridge.ticket_sales_daily
    WHERE ai_analytics.in_scope(event_id);

COMMENT ON VIEW ai_analytics.v_booking_summary_daily IS 'Orders per event, day and status. Use PAID and CONFIRMED order totals for order revenue in VND. No buyer data.';
COMMENT ON VIEW ai_analytics.v_ticket_types IS 'Ticket classes and sale capacity by event and showtime. Price in VND.';
COMMENT ON VIEW ai_analytics.v_ticket_sales_daily IS 'Primary issued tickets per event, tier and day, with checks-in and purchase-price totals in VND. Excludes revoked tickets. Use booking totals for order revenue, including paid orders awaiting tickets.';
GRANT SELECT ON ai_analytics.v_booking_summary_daily, ai_analytics.v_ticket_types,
    ai_analytics.v_ticket_sales_daily TO ai_readonly;
COMMIT;
