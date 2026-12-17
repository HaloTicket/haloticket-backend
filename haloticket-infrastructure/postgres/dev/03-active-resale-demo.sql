-- Local only. This fixture records simulated purchases, never calls a payment gateway
-- and never sends email. Run on the development cluster, with the December 2026
-- event import and demo customers. Test without -v apply=true before committing.
-- psql -X -U haloticket -d postgres -v local_demo=true -v apply=true -f 03-active-resale-demo.sql
\set ON_ERROR_STOP on
\if :{?local_demo}
\else
    \set local_demo false
\endif
\if :local_demo
\else
    DO $$ BEGIN RAISE EXCEPTION 'Local demo only. Pass -v local_demo=true'; END $$;
\endif
\if :{?apply}
\else
    \set apply false
\endif

\connect user_db
WITH participants(slot, email) AS (VALUES
    (1,'seller1@haloticket.vn'), (2,'haloticket-ix-5@example.test'),
    (3,'haloticket-ix-9@example.test'), (4,'customer@haloticket.vn')
)
SELECT jsonb_agg(jsonb_build_object('slot', slot, 'subject', keycloak_id, 'email', u.email, 'name', full_name)) AS accounts
FROM participants p JOIN users u ON p.email = u.email
JOIN user_roles r ON r.user_id = u.id AND r.role = 'CUSTOMER'
WHERE u.status = 'ACTIVE' AND (keycloak_id LIKE 'ixdemo:%' OR keycloak_id LIKE 'e0000000-%')
HAVING count(DISTINCT keycloak_id) = 4 AND count(*) = 4
\gset

\connect event_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
BEGIN;
-- Only single-show demo events. Never extend eligibility to a past performance.
CREATE TEMP TABLE shows AS
WITH plan(event_id, quantities, percentages) AS (VALUES
    ('tbx-demo-26866', ARRAY[2,1,3,2], ARRAY[95,85,105,100]),
    ('tbx-demo-26854', ARRAY[1,2,1,0], ARRAY[100,90,105,0]),
    ('tbx-demo-26770', ARRAY[2,2,1,1], ARRAY[90,100,95,105]),
    ('tbx-demo-26877', ARRAY[1,1,3,0], ARRAY[110,95,100,0])
)
SELECT p.*, s.id AS showtime_id, e.min_price::integer AS face,
       s.sale_start_time AS sale_start, s.sale_end_time AS sale_end,
       timestamp '2026-12-13 08:00' AS opens, s.start_time - interval '1 hour' AS closes,
       'rs26-type-' || right(e.id,5) AS tier_id
FROM plan p JOIN events e ON e.id = p.event_id JOIN event_showtimes s ON s.event_id = e.id
WHERE e.event_status IN ('APPROVED','LIVE') AND e.event_approval_status = 'APPROVED'
  AND e.min_price > 0 AND s.start_time > localtimestamp + interval '1 hour'
  AND s.sale_start_time <= timestamp '2026-12-13 08:00' AND s.sale_end_time > timestamp '2026-12-16'
  AND localtimestamp >= timestamp '2026-12-18'
  AND EXISTS (SELECT 1 FROM platform_transfer_policy WHERE id = 1 AND resale_enabled AND gift_enabled
    AND min_resale_percent <= 80 AND max_resale_percent >= 120 AND max_service_fee_percent >= 5
    AND NOT require_gift_ekyc AND max_gift_count >= 1);
DO $$ BEGIN
    IF (SELECT count(*) FROM shows) <> 4 OR (SELECT count(DISTINCT event_id) FROM shows) <> 4 THEN
        RAISE EXCEPTION 'Expected four upcoming demo shows and compatible platform policies';
    END IF;
END $$;

INSERT INTO resale_policies (id,event_id,enabled,min_price_percent,max_price_percent,terms_version,
    version,created_at,updated_at,ticket_type_scope,service_fee_percent,require_approval,opens_at,closes_at)
SELECT 'rs26-resale-' || event_id,event_id,true,80,120,'demo-v1',0,opens,opens,'ALL',5,false,opens,closes
FROM shows ON CONFLICT (event_id) DO NOTHING;
INSERT INTO gift_policies (id,event_id,enabled,invitation_ttl_hours,ticket_type_scope,version,
    created_at,updated_at,require_ekyc,max_gift_count,opens_at,closes_at)
SELECT 'rs26-gift-' || event_id,event_id,true,24,'ALL',0,opens,opens,false,1,opens,closes
FROM shows ON CONFLICT (event_id) DO NOTHING;

-- Reject unrelated/modified policies instead of overriding organizer choices.
SELECT jsonb_agg(s) AS schedule
FROM shows s JOIN resale_policies r USING(event_id) JOIN gift_policies g USING(event_id)
WHERE r.id = 'rs26-resale-' || s.event_id AND g.id = 'rs26-gift-' || s.event_id
  AND r.version = 0 AND g.version = 0 AND r.enabled AND g.enabled
  AND r.closes_at = s.closes AND g.closes_at = s.closes
HAVING count(*) = 4
\gset

-- The two login accounts each retain two unlocked tickets per event.
WITH orders AS (
    SELECT event_id,showtime_id,tier_id,face,sale_start,sale_end,opens,closes,a.*,
           'rs26-' || right(event_id,5) || '-' || slot AS ref,
           quantities[slot] AS listed, quantities[slot] + CASE WHEN slot IN (1,4) THEN 2 ELSE 0 END AS qty,
           round(face * percentages[slot] / 100.0) AS price,
           opens + interval '1 day' + slot * interval '47 minutes' AS bought,
           opens + interval '3 days' + slot * interval '2 hours' + right(event_id,2)::integer * interval '15 minutes' AS posted
    FROM shows CROSS JOIN jsonb_to_recordset(:'accounts'::jsonb) a(slot int, subject text, email text, name text)
)
SELECT jsonb_agg(orders) AS orders FROM orders
\gset
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect booking_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
BEGIN;
CREATE TEMP TABLE orders AS SELECT * FROM jsonb_to_recordset(:'orders'::jsonb)
    d(ref text,event_id text,showtime_id text,tier_id text,subject text,email text,name text,qty int,face int,bought timestamp);
INSERT INTO bookings (id,booking_code,event_id,showtime_id,customer_id,customer_email,customer_name,status,
    subtotal,discount_amount,total_amount,created_at,updated_at,expired_at,ga_reserved,reissue_attempts)
SELECT ref,upper(ref),event_id,showtime_id,subject,email,name,'PAID',face*qty,0,face*qty,bought,
       bought + interval '1 minute',bought + interval '15 minutes',true,0 FROM orders
ON CONFLICT (id) DO NOTHING;
INSERT INTO booking_items (id,booking_id,ticket_type_id,quantity,unit_price,sub_total)
SELECT ref || '-item',ref,tier_id,qty,face,face*qty FROM orders ON CONFLICT (id) DO NOTHING;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect payment_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
BEGIN;
CREATE TEMP TABLE orders AS SELECT * FROM jsonb_to_recordset(:'orders'::jsonb)
    d(ref text,qty int,face int,bought timestamp);
INSERT INTO payments (id,booking_id,booking_code,amount,status,method,provider,created_at,updated_at)
SELECT 'pay-' || ref,ref,upper(ref),face*qty,'SUCCESS','VNPAY','VNPAY_GATEWAY',bought,bought + interval '1 minute'
FROM orders ON CONFLICT (id) DO NOTHING;
INSERT INTO payment_transactions (id,payment_id,gateway_ref_id,status,created_at)
SELECT 'txn-' || ref,'pay-' || ref,'LOCAL-DEMO-' || ref,'SUCCESS',bought + interval '1 minute'
FROM orders ON CONFLICT (id) DO NOTHING;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect ticket_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
BEGIN;
CREATE TEMP TABLE orders AS SELECT * FROM jsonb_to_recordset(:'orders'::jsonb)
    d(ref text,event_id text,showtime_id text,tier_id text,subject text,face int,qty int,listed int,
      sale_start timestamp,sale_end timestamp,bought timestamp,posted timestamp,closes timestamp,price numeric);
INSERT INTO ticket_types (id,event_id,showtime_id,name,price,is_free,total_quantity,initial_quantity,
    reserved_quantity,min_per_order,max_per_order,ticket_type_status,created_at,updated_at,start_sale_date,end_sale_date,version)
SELECT tier_id,event_id,showtime_id,'Vé tiêu chuẩn',face,false,100-sum(qty),100,0,1,6,'ACTIVE',
       sale_start,max(bought) + interval '1 minute',sale_start,sale_end,0
FROM orders GROUP BY tier_id,event_id,showtime_id,face,sale_start,sale_end ON CONFLICT (id) DO NOTHING;
UPDATE ticket_types t SET description = format(
    'Vé tiêu chuẩn dành cho 1 người. Có thể bán lại hoặc tặng vé đến %s (giờ Việt Nam). Mỗi vé được tặng tối đa 1 lần. Vé đang rao bán cần được gỡ trước khi tặng.',
    to_char(s.closes, 'HH24 DD/MM/YYYY'))
FROM jsonb_to_recordset(:'schedule'::jsonb) s(event_id text,tier_id text,closes timestamp)
WHERE t.id = s.tier_id AND t.event_id = s.event_id AND t.description IS NULL;
INSERT INTO ticket_stock_reservations (id,booking_id,created_at,expires_at,quantity,status,ticket_type_id,updated_at)
SELECT 'stock-' || ref,ref,bought,bought + interval '15 minutes',qty,'CONSUMED',tier_id,bought + interval '1 minute'
FROM orders ON CONFLICT (id) DO NOTHING;
CREATE TEMP TABLE issued AS
SELECT o.*, n, ref || '-t' || n AS ticket_id,ref || '-saga' AS saga_id,
       CASE WHEN n <= listed THEN ref || '-saga' ||
         CASE WHEN listed > 1 THEN ':' || ref || '-t' || n ELSE '' END END AS op_id
FROM orders o CROSS JOIN LATERAL generate_series(1,qty) n;
INSERT INTO tickets (id,booking_id,event_id,showtime_id,ticket_type_id,owner_id,status,created_at,issued_at,
    original_price,purchase_price,acquisition_type,qr_code_hash,qr_version,lock_operation_id,version,gift_transfer_count)
SELECT ticket_id,ref,event_id,showtime_id,tier_id,subject,
       CASE WHEN op_id IS NULL THEN 'VALID' ELSE 'LOCKED_FOR_RESALE' END,
       bought + interval '1 minute',bought + interval '1 minute',face,face,'PRIMARY',gen_random_uuid()::text,1,op_id,0,0
FROM issued ON CONFLICT (id) DO NOTHING;
INSERT INTO ticket_operations (id,operation_id,saga_id,ticket_id,actor_id,expected_owner_id,purpose,state,version,created_at,updated_at)
SELECT ticket_id || '-lock',op_id,saga_id,ticket_id,subject,subject,'RESALE','LOCKED',0,posted,posted
FROM issued WHERE op_id IS NOT NULL ON CONFLICT (id) DO NOTHING;

-- Build the published snapshot from locked tickets only, never relist a transferred ticket.
WITH lots AS (
    SELECT i.ref,i.event_id,i.showtime_id,i.tier_id,i.subject,i.face,i.listed,i.price,i.posted,i.closes,
           i.saga_id,i.ref || '-listing' AS listing_id,tt.name AS tier,
           array_agg(i.ticket_id ORDER BY n) AS ids,
           jsonb_agg(jsonb_build_object('ticketId',i.ticket_id,'ticketTypeId',i.tier_id,'showtimeId',i.showtime_id,
               'ticketTypeName',tt.name,'originalPrice',i.face,'sold',false) ORDER BY n) AS members
    FROM issued i JOIN tickets t ON t.id = i.ticket_id AND t.owner_id = i.subject AND t.lock_operation_id = i.op_id
    JOIN ticket_types tt ON tt.id = t.ticket_type_id AND tt.event_id = i.event_id AND tt.price = i.face
    JOIN ticket_operations op ON op.operation_id = i.op_id AND op.ticket_id = t.id AND op.state = 'LOCKED'
    WHERE t.status = 'LOCKED_FOR_RESALE' AND t.used_at IS NULL AND t.original_price = i.face
    GROUP BY i.ref,i.event_id,i.showtime_id,i.tier_id,i.subject,i.face,i.listed,i.price,i.posted,i.closes,i.saga_id,tt.name
    HAVING count(*) = i.listed
)
SELECT coalesce(jsonb_agg(lots),'[]') AS lots FROM lots
\gset
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect marketplace_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
BEGIN;
INSERT INTO event_transfer_policy_state (event_id,resale_enabled,resale_version,gift_enabled,gift_version,
    resale_opens_at,resale_closes_at,gift_opens_at,gift_closes_at,updated_at)
SELECT event_id,true,0,true,0,opens,closes,opens,closes,opens FROM jsonb_to_recordset(:'schedule'::jsonb)
    d(event_id text,opens timestamp,closes timestamp) ON CONFLICT (event_id) DO NOTHING;
CREATE TEMP TABLE lots AS SELECT *,ceil(face*.8) AS floor_price,floor(face*1.2) AS ceiling_price
FROM jsonb_to_recordset(:'lots'::jsonb)
    d(ref text,event_id text,showtime_id text,tier_id text,subject text,face int,listed int,price numeric,
      posted timestamptz,closes timestamptz,saga_id text,listing_id text,tier text,ids text[],members jsonb);
INSERT INTO marketplace_sagas (id,type,ticket_id,actor_id,business_id,state,step,payload,idempotency_key,
    request_hash,retry_count,version,created_at,updated_at,deadline_at)
SELECT saga_id,'RESALE_LISTING',ids[1],subject,listing_id,'COMPLETED','LISTING_ACTIVE',
       jsonb_build_object('scenario','LOCAL_RESALE_DEMO','sagaId',saga_id,'ticketId',ids[1],'ticketIds',ids,
           'tickets',members,'sellerId',subject,'eventId',event_id,'price',price,'quantity',listed,'allowRetail',true,
           'originalPrice',face,'minPrice',floor_price,'maxPrice',ceiling_price,'policyVersion',0,'closesAt',closes,
           'ticketTypeName',tier,'termsVersion','demo-v1','serviceFeePercent',5,'requireApproval',false)::text,
       ref,md5(ref),0,0,posted,posted,closes
FROM lots ON CONFLICT (id) DO NOTHING;
WITH created AS (
    INSERT INTO ticket_listings (id,ticket_id,event_id,seller_id,saga_id,status,price,original_price,
        min_price_snapshot,max_price_snapshot,policy_version,terms_version,service_fee_percent,quantity,
        allow_retail,ticket_type_name_snapshot,published_at,expires_at,version,created_at,updated_at)
    SELECT listing_id,ids[1],event_id,subject,saga_id,'ACTIVE',price,face,floor_price,ceiling_price,0,
           'demo-v1',5,listed,true,tier,posted,closes,0,posted,posted
    FROM lots ON CONFLICT (id) DO NOTHING RETURNING id
)
INSERT INTO ticket_listing_members (listing_id,ticket_id,ticket_type_id,showtime_id,ticket_type_name,original_price,sold)
SELECT l.listing_id,ticket_id,l.tier_id,l.showtime_id,l.tier,l.face,false
FROM lots l JOIN created c ON c.id = l.listing_id CROSS JOIN LATERAL unnest(l.ids) ticket_id;

SELECT event_id,count(DISTINCT seller_id) AS sellers,count(*) AS listings,sum(quantity) AS tickets,min(price) AS min_price
FROM ticket_listings WHERE id LIKE 'rs26-%' AND status='ACTIVE' AND expires_at > now()
GROUP BY event_id ORDER BY event_id;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

-- Publish only the approved demo records from this fixture, after creating their tickets.
\connect event_db
BEGIN;
UPDATE events e SET is_private = false,
    title = replace(e.title, 'The Golden Nighgt 2027', 'The Golden Night 2027'),
    updated_at = now()
FROM jsonb_to_recordset(:'schedule'::jsonb) s(event_id text,showtime_id text)
WHERE e.id = s.event_id AND e.is_private AND e.event_approval_status = 'APPROVED'
  AND e.event_status IN ('APPROVED','LIVE') AND e.draft_deleted_at IS NULL
  AND EXISTS (SELECT 1 FROM event_showtimes st WHERE st.id = s.showtime_id AND st.event_id = e.id)
RETURNING e.id,e.title,e.is_private;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif
