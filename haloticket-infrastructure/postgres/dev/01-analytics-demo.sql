-- Run explicitly on the local developer cluster with -v local_demo=true.
-- Uses the imported demo catalog and the seeded customer. Safe to rerun without changing existing data.
\set ON_ERROR_STOP on
\if :{?local_demo}
\else
    \set local_demo false
\endif
\if :local_demo
\else
    DO $$ BEGIN RAISE EXCEPTION 'Pass local_demo=true only on the local developer cluster'; END $$;
\endif

\connect user_db
SELECT id AS customer_id, email AS customer_email, full_name AS customer_name
FROM public.users WHERE id = '33333333-3333-3333-3333-333333333333'
\gset

\connect event_db
CREATE TEMP TABLE demo_orders AS
WITH fixtures(event_id, price, capacity) AS (
    VALUES ('tbx-demo-25886', 180000, 60),
           ('tbx-demo-26692', 320000, 48),
           ('tbx-demo-26706', 450000, 72)
), sales_windows AS (
    SELECT f.*, s.id AS showtime_id, s.sale_start_time AS sale_start, s.sale_end_time AS sale_end,
           least(s.sale_end_time, s.start_time, s.sale_start_time + interval '4 days') AS latest_sale
    FROM fixtures f
    JOIN LATERAL (
        SELECT * FROM public.event_showtimes WHERE event_id = f.event_id
          AND sale_start_time < least(sale_end_time, start_time)
        ORDER BY sale_end_time DESC, id LIMIT 1
    ) s ON true
)
SELECT event_id, showtime_id, price, capacity, sale_start, sale_end,
       'analytics-demo-type-' || event_id AS ticket_type_id,
       'analytics-demo-order-' || event_id || '-' || n AS booking_id,
       'HLDEMO-' || right(event_id, 5) || '-' || n AS booking_code,
       1 + mod(n + capacity / 12, 3) AS quantity, n < 6 AS paid,
       sale_start + (latest_sale - sale_start) * (n * 2 - 1) / 12 AS ordered_at
FROM sales_windows CROSS JOIN generate_series(1, 6) AS order_number(n);

DO $$
BEGIN
    IF (SELECT count(*) FROM demo_orders) <> 18 THEN
        RAISE EXCEPTION 'Expected three demo events with showtimes and sale windows';
    END IF;
END $$;

SELECT jsonb_agg(to_jsonb(demo_orders)) AS orders FROM demo_orders \gset

\connect booking_db
BEGIN;
CREATE TEMP TABLE demo_orders ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'orders'::jsonb) AS r(
    event_id text, showtime_id text, price integer, ticket_type_id text, booking_id text, booking_code text,
    quantity integer, paid boolean, ordered_at timestamp
);
INSERT INTO public.bookings (
    id, booking_code, event_id, showtime_id, customer_id, customer_email, customer_name, status,
    subtotal, discount_amount, total_amount, created_at, updated_at, expired_at, ga_reserved, reissue_attempts
)
SELECT booking_id, booking_code, event_id, showtime_id, :'customer_id', :'customer_email', :'customer_name',
       CASE WHEN paid THEN 'PAID' ELSE 'EXPIRED' END, price * quantity, 0, price * quantity,
       ordered_at, ordered_at, ordered_at + interval '15 minutes', false, 0
FROM demo_orders ON CONFLICT (id) DO NOTHING;
INSERT INTO public.booking_items (id, booking_id, ticket_type_id, quantity, unit_price, sub_total)
SELECT booking_id || '-item', booking_id, ticket_type_id, quantity, price, price * quantity
FROM demo_orders ON CONFLICT (id) DO NOTHING;
COMMIT;

\connect payment_db
BEGIN;
CREATE TEMP TABLE demo_orders ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'orders'::jsonb) AS r(
    booking_id text, booking_code text, price integer, quantity integer, paid boolean, ordered_at timestamp
);
INSERT INTO public.payments (id, booking_id, booking_code, amount, status, method, provider, created_at, updated_at)
SELECT 'payment-' || booking_id, booking_id, booking_code, price * quantity,
       CASE WHEN paid THEN 'SUCCESS' ELSE 'FAILED' END, 'VNPAY', 'VNPAY_GATEWAY', ordered_at, ordered_at
FROM demo_orders ON CONFLICT (id) DO NOTHING;
INSERT INTO public.payment_transactions (id, payment_id, gateway_ref_id, status, created_at)
SELECT 'txn-' || booking_id, 'payment-' || booking_id, booking_code,
       CASE WHEN paid THEN 'SUCCESS' ELSE 'FAILED' END, ordered_at
FROM demo_orders ON CONFLICT (id) DO NOTHING;
COMMIT;

\connect ticket_db
BEGIN;
CREATE TEMP TABLE demo_orders ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'orders'::jsonb) AS r(
    booking_id text, event_id text, showtime_id text, ticket_type_id text, price integer, quantity integer,
    capacity integer, paid boolean, ordered_at timestamp, sale_start timestamp, sale_end timestamp
);
INSERT INTO public.ticket_types (
    id, event_id, showtime_id, name, price, is_free, total_quantity, initial_quantity, reserved_quantity,
    min_per_order, max_per_order, ticket_type_status, created_at, updated_at, start_sale_date, end_sale_date
)
SELECT ticket_type_id, event_id, showtime_id, 'Vé tiêu chuẩn (demo)', price, false,
       capacity - sum(quantity) FILTER (WHERE paid), capacity, 0, 1, 5, 'ACTIVE',
       sale_start, max(ordered_at), sale_start, sale_end
FROM demo_orders
GROUP BY ticket_type_id, event_id, showtime_id, price, capacity, sale_start, sale_end
ON CONFLICT (id) DO NOTHING;
INSERT INTO public.tickets (
    id, booking_id, event_id, showtime_id, ticket_type_id, owner_id, status, created_at, issued_at,
    original_price, purchase_price, acquisition_type, qr_code_hash, qr_version
)
SELECT 'ticket-' || booking_id || '-' || n, booking_id, event_id, showtime_id, ticket_type_id, :'customer_id',
       'VALID', ordered_at, ordered_at, price, price, 'PRIMARY', md5(booking_id || ':' || n), 1
FROM demo_orders CROSS JOIN LATERAL generate_series(1, quantity) AS ticket_number(n)
WHERE paid ON CONFLICT (id) DO NOTHING;
COMMIT;
