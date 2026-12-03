-- Chỉ dùng trên môi trường phát triển cục bộ. Truyền -v local_demo=true để chạy thử rồi hoàn tác.
-- Thêm -v apply=true để lưu. Dùng lại đơn và vé đã phát hành, với mã và thời điểm cố định.
\set ON_ERROR_STOP on
\if :{?local_demo}
\else
    \set local_demo false
\endif
\if :local_demo
\else
    DO $$ BEGIN RAISE EXCEPTION 'This seed is restricted to the local demo cluster'; END $$;
\endif
\if :{?apply}
\else
    \set apply false
\endif

\connect user_db
SELECT jsonb_agg(jsonb_build_object('id', id, 'subject', keycloak_id, 'email', email)) AS accounts
FROM users WHERE id IN ('dec00000-0000-4000-8000-000000000001',
    'dec00000-0000-4000-8000-000000000002', 'dec00000-0000-4000-8000-000000000003')
  AND email LIKE '%@example.test' AND status = 'ACTIVE' AND keycloak_id LIKE 'ixdemo:%'
\gset

\connect ticket_db
SET TIME ZONE 'Asia/Ho_Chi_Minh';
CREATE TEMP TABLE transfer_demo AS
WITH plan(code, ticket_id, event_id, kind, outcome, recipient_id, started_at, ended_at, adjusted_price) AS (
    VALUES
    ('resale-01', 'rep-tkt-06-1', 'tbx-demo-26692', 'RESALE', 'SOLD', 'dec00000-0000-4000-8000-000000000002',
        timestamptz '2026-11-29 09:10+07', timestamptz '2026-11-29 10:00+07', 300000),
    ('resale-02', 'rep-tkt-03-1', 'tbx-demo-26706', 'RESALE', 'SOLD', 'dec00000-0000-4000-8000-000000000001',
        timestamptz '2026-12-02 13:15+07', timestamptz '2026-12-02 14:15+07', 480000),
    ('resale-03', 'rep-tkt-06-4', 'tbx-demo-26692', 'RESALE', 'EXPIRED', NULL,
        timestamptz '2026-11-30 08:00+07', timestamptz '2026-12-01 08:00+07', NULL),
    ('resale-04', 'rep-tkt-03-4', 'tbx-demo-26706', 'RESALE', 'CANCELLED', NULL,
        timestamptz '2026-12-01 08:00+07', timestamptz '2026-12-01 10:00+07', NULL),
    ('gift-01', 'rep-tkt-06-2', 'tbx-demo-26692', 'GIFT', 'COMPLETED', 'dec00000-0000-4000-8000-000000000003',
        timestamptz '2026-11-30 08:30+07', timestamptz '2026-11-30 09:15+07', NULL),
    ('gift-02', 'rep-tkt-03-2', 'tbx-demo-26706', 'GIFT', 'COMPLETED', 'dec00000-0000-4000-8000-000000000002',
        timestamptz '2026-12-03 09:30+07', timestamptz '2026-12-03 10:25+07', NULL),
    ('gift-03', 'rep-tkt-06-3', 'tbx-demo-26692', 'GIFT', 'EXPIRED', 'dec00000-0000-4000-8000-000000000002',
        timestamptz '2026-12-01 11:00+07', timestamptz '2026-12-02 11:00+07', NULL),
    ('gift-04', 'rep-tkt-03-3', 'tbx-demo-26706', 'GIFT', 'CANCELLED', 'dec00000-0000-4000-8000-000000000001',
        timestamptz '2026-12-02 09:00+07', timestamptz '2026-12-02 10:00+07', NULL)
),
accounts AS (SELECT * FROM jsonb_to_recordset(:'accounts'::jsonb) AS a(id text, subject text, email text))
SELECT p.*, 'transfer-demo-' || p.code AS key, t.booking_id, t.ticket_type_id, t.showtime_id,
       tt.name AS tier, t.original_price, coalesce(p.adjusted_price, t.original_price) AS price,
       ceil(t.original_price * .80) AS min_price, floor(t.original_price * 1.20) AS max_price,
       sender.id AS sender_id, sender.subject AS sender_subject, recipient.subject AS recipient_subject,
       recipient.email AS recipient_email
FROM plan p
JOIN tickets t ON t.id = p.ticket_id AND t.event_id = p.event_id
JOIN ticket_types tt ON tt.id = t.ticket_type_id
JOIN accounts sender ON sender.id = CASE p.event_id
    WHEN 'tbx-demo-26692' THEN 'dec00000-0000-4000-8000-000000000001'
    ELSE 'dec00000-0000-4000-8000-000000000003' END
LEFT JOIN accounts recipient ON recipient.id = p.recipient_id
WHERE t.issued_at <= p.started_at AND t.used_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM checkins c WHERE c.ticket_id = t.id)
  AND t.original_price > 0
  AND (p.recipient_id IS NULL OR (recipient.subject IS NOT NULL AND recipient.subject <> sender.subject))
  AND (
    (t.status = 'VALID' AND t.lock_operation_id IS NULL AND t.owner_id IN (sender.id, sender.subject)
      AND t.acquisition_type = 'PRIMARY' AND t.gift_transfer_count = 0)
    OR (t.status IN ('VALID','USED') AND t.owner_id = recipient.subject
      AND EXISTS (SELECT 1 FROM ticket_operations op WHERE op.ticket_id = t.id
        AND op.operation_id = 'transfer-demo-' || p.code || ':transfer' AND op.state = 'TRANSFERRED'))
  );

DO $$ BEGIN
    IF (SELECT count(*) FROM transfer_demo) <> 8 OR
       EXISTS (SELECT 1 FROM transfer_demo WHERE ended_at > now() OR price NOT BETWEEN min_price AND max_price) THEN
        RAISE EXCEPTION 'Unexpected demo ticket state, user mapping, date or price';
    END IF;
END $$;
SELECT jsonb_agg(to_jsonb(transfer_demo)) AS rows FROM transfer_demo \gset

\connect booking_db
CREATE TEMP TABLE transfer_demo AS
SELECT booking_id, event_id, sender_id FROM jsonb_to_recordset(:'rows'::jsonb)
    AS demo(booking_id text, event_id text, sender_id text);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM transfer_demo d WHERE NOT EXISTS (
        SELECT 1 FROM bookings b WHERE b.id = d.booking_id AND b.event_id = d.event_id
            AND b.status = 'PAID' AND b.customer_id = d.sender_id)) THEN
        RAISE EXCEPTION 'Demo ticket has no matching paid original booking';
    END IF;
END $$;

\connect event_db
BEGIN;
SET LOCAL TIME ZONE 'Asia/Ho_Chi_Minh';
CREATE TEMP TABLE transfer_demo ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'rows'::jsonb)
 AS r(event_id text, showtime_id text, started_at timestamptz, ended_at timestamptz);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM transfer_demo d WHERE NOT EXISTS (
        SELECT 1 FROM events e JOIN event_showtimes s ON s.event_id = e.id AND s.id = d.showtime_id
        WHERE e.id = d.event_id AND e.event_approval_status = 'APPROVED'
          AND e.primary_organizer_id IS NOT NULL AND d.ended_at < s.start_time)) THEN
        RAISE EXCEPTION 'Demo transfer must precede the exact approved showtime';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM platform_transfer_policy WHERE id=1 AND resale_enabled AND gift_enabled
        AND NOT require_gift_ekyc AND min_resale_percent <= 80 AND max_resale_percent >= 120
        AND max_service_fee_percent >= 5 AND (max_gift_count = 0 OR max_gift_count >= 3)) THEN
        RAISE EXCEPTION 'Platform policy does not permit this demo configuration';
    END IF;
END $$;
INSERT INTO resale_policies (id,event_id,enabled,min_price_percent,max_price_percent,terms_version,
    version,created_at,updated_at,ticket_type_scope,service_fee_percent,require_approval)
SELECT 'transfer-demo-resale-' || event_id,event_id,true,80,120,'demo-v1',0,min(started_at),min(started_at),'ALL',5,false
FROM transfer_demo GROUP BY event_id ON CONFLICT (event_id) DO NOTHING;
INSERT INTO gift_policies (id,event_id,enabled,invitation_ttl_hours,ticket_type_scope,version,created_at,updated_at,
    require_ekyc,max_gift_count)
SELECT 'transfer-demo-gift-' || event_id,event_id,true,24,'ALL',0,min(started_at),min(started_at),false,3
FROM transfer_demo GROUP BY event_id ON CONFLICT (event_id) DO NOTHING;
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM transfer_demo d JOIN resale_policies r USING(event_id) JOIN gift_policies g USING(event_id)
        WHERE r.id NOT LIKE 'transfer-demo-%' OR g.id NOT LIKE 'transfer-demo-%'
           OR NOT r.enabled OR NOT g.enabled OR r.version <> 0 OR g.version <> 0) THEN
        RAISE EXCEPTION 'An event already has its own transfer configuration';
    END IF;
END $$;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect payment_db
BEGIN;
SET LOCAL TIME ZONE 'Asia/Ho_Chi_Minh';
CREATE TEMP TABLE transfer_demo ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'rows'::jsonb)
 AS r(key text, kind text, outcome text, price numeric, started_at timestamptz, ended_at timestamptz, booking_id text);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM transfer_demo d WHERE NOT EXISTS (
        SELECT 1 FROM payments p WHERE p.booking_id=d.booking_id AND p.status='SUCCESS')) THEN
        RAISE EXCEPTION 'Missing payment for primary demo booking';
    END IF;
END $$;
INSERT INTO payments (id,booking_id,booking_code,amount,method,provider,status,created_at,updated_at)
SELECT key||':payment',key||':transaction','RSL-'||key||':transaction',price,
    'VNPAY','VNPAY_GATEWAY','SUCCESS',ended_at-interval '2 minutes',ended_at-interval '1 minute'
FROM transfer_demo WHERE outcome='SOLD' ON CONFLICT (id) DO NOTHING;
INSERT INTO outbox_events (id,aggregate_id,aggregate_type,event_type,topic,payload,status,
    retry_count,created_at,processed_at)
SELECT key||':payment-confirmation',key||':payment','PAYMENT','PAYMENT_COMPLETED','haloticket.payment.completed.v1',
    jsonb_build_object('messageId', key||':payment-confirmation','bookingId',key||':transaction',
      'paymentId',key||':payment','amount',price,'currency','VND','source','LOCAL_TRANSFER_DEMO')::text,
    'PROCESSED',0,ended_at-interval '1 minute',ended_at-interval '1 minute'
FROM transfer_demo WHERE outcome='SOLD' ON CONFLICT (id) DO NOTHING;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect marketplace_db
BEGIN;
SET LOCAL TIME ZONE 'Asia/Ho_Chi_Minh';
CREATE TEMP TABLE transfer_demo ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'rows'::jsonb)
 AS r(key text,ticket_id text,event_id text,kind text,outcome text,ticket_type_id text,showtime_id text,tier text,
     original_price numeric,price numeric,min_price numeric,max_price numeric,sender_subject text,recipient_subject text,
     recipient_email text,started_at timestamptz,ended_at timestamptz);

INSERT INTO marketplace_sagas (id,type,ticket_id,actor_id,business_id,state,step,payload,idempotency_key,request_hash,
    retry_count,last_error,version,created_at,updated_at)
SELECT key||':saga',CASE WHEN kind='RESALE' THEN 'RESALE_LISTING' ELSE 'GIFT_TRANSFER' END,
    ticket_id,sender_subject,key,CASE WHEN outcome IN ('SOLD','COMPLETED') THEN 'COMPLETED' ELSE 'COMPENSATED' END,
    CASE WHEN outcome='SOLD' THEN 'LISTING_CREATED' WHEN outcome='COMPLETED' THEN 'TRANSFER_COMPLETED' ELSE 'RELEASE_CONFIRMED' END,
    jsonb_build_object('scenario','LOCAL_TRANSFER_DEMO','eventId',event_id,'ticketId',ticket_id,'ticketIds',jsonb_build_array(ticket_id))::text,
    key||':idempotency',md5(key),0,
    CASE WHEN outcome='EXPIRED' THEN 'SAGA_EXPIRED' WHEN outcome='CANCELLED'
        THEN CASE WHEN kind='RESALE' THEN 'SELLER_CANCELLED' ELSE 'SENDER_CANCELLED' END END,
    0,started_at,ended_at FROM transfer_demo ON CONFLICT (id) DO NOTHING;

INSERT INTO ticket_listings (id,ticket_id,event_id,seller_id,saga_id,status,price,original_price,
    min_price_snapshot,max_price_snapshot,policy_version,terms_version,service_fee_percent,quantity,allow_retail,
    ticket_type_name_snapshot,published_at,sold_at,expires_at,moderated_at,moderated_by,moderation_reason,
    version,created_at,updated_at)
SELECT key,ticket_id,event_id,sender_subject,key||':saga',outcome,price,original_price,
    min_price,max_price,0,'demo-v1',5,CASE WHEN outcome='SOLD' THEN 0 ELSE 1 END,true,
    tier,started_at,CASE WHEN outcome='SOLD' THEN ended_at END,
    CASE WHEN outcome='EXPIRED' THEN ended_at ELSE started_at+interval '24 hours' END,
    CASE WHEN outcome='CANCELLED' THEN ended_at END, CASE WHEN outcome='CANCELLED' THEN sender_subject END,
    CASE WHEN outcome='CANCELLED' THEN 'SELLER_CANCELLED' END,0,started_at,ended_at
FROM transfer_demo WHERE kind='RESALE' ON CONFLICT (id) DO NOTHING;
INSERT INTO ticket_listing_members (listing_id,ticket_id,ticket_type_id,showtime_id,ticket_type_name,original_price,sold)
SELECT key,ticket_id,ticket_type_id,showtime_id,tier,original_price,outcome='SOLD'
FROM transfer_demo d WHERE kind='RESALE' AND NOT EXISTS (SELECT 1 FROM ticket_listing_members m WHERE m.listing_id=d.key AND m.ticket_id=d.ticket_id);

INSERT INTO marketplace_sagas (id,type,ticket_id,actor_id,business_id,state,step,payload,idempotency_key,request_hash,
    retry_count,version,created_at,updated_at)
SELECT key||':purchase', 'RESALE_PURCHASE',ticket_id,recipient_subject,key||':transaction',
    'COMPLETED','PURCHASE_COMPLETED','{}',key||':purchase-idempotency',md5(key||':purchase'),0,0,
    ended_at-interval '1 minute',ended_at FROM transfer_demo WHERE outcome='SOLD' ON CONFLICT (id) DO NOTHING;
INSERT INTO marketplace_transactions (id,ticket_listing_id,seller_id,buyer_id,amount,currency,status,
    payment_id,payment_reference,saga_id,service_fee_percent,selection_explicit,reservation_expires_at,completed_at,
    version,created_at,updated_at)
SELECT key||':transaction',key,sender_subject,recipient_subject,price,'VND','COMPLETED',
    key||':payment',key||':reservation',key||':purchase',5,true,ended_at+interval '5 minutes',ended_at,
    0,ended_at-interval '5 minutes',ended_at FROM transfer_demo WHERE outcome='SOLD' ON CONFLICT (id) DO NOTHING;
INSERT INTO marketplace_transaction_tickets (transaction_id,ticket_id)
SELECT key||':transaction',ticket_id FROM transfer_demo d WHERE outcome='SOLD' AND NOT EXISTS (
    SELECT 1 FROM marketplace_transaction_tickets m WHERE m.transaction_id=d.key||':transaction' AND m.ticket_id=d.ticket_id);

INSERT INTO ticket_transfers (id,marketplace_transaction_id,ticket_id,event_id,ticket_type_name,type,status,
    from_user_id,to_user_id,recipient_email,saga_id,invitation_expires_at,cancellation_reason,require_ekyc,max_gift_count,
    created_at,transferred_at,version)
SELECT key||':transfer',CASE WHEN kind='RESALE' THEN key||':transaction' END,ticket_id,event_id,tier,kind,
    CASE WHEN outcome IN ('SOLD','COMPLETED') THEN 'COMPLETED' ELSE 'CANCELLED' END,
    sender_subject,recipient_subject,CASE WHEN kind='GIFT' THEN recipient_email END,
    CASE WHEN kind='RESALE' THEN key||':purchase' ELSE key||':saga' END,
    CASE WHEN kind='GIFT' THEN started_at+interval '24 hours' END,
    CASE WHEN outcome='EXPIRED' THEN 'SAGA_EXPIRED' WHEN outcome='CANCELLED' THEN 'SENDER_CANCELLED' END,
    false,CASE WHEN kind='GIFT' THEN 3 ELSE 0 END,
    CASE WHEN kind='RESALE' THEN ended_at-interval '1 minute' ELSE started_at END,
    CASE WHEN outcome IN ('SOLD','COMPLETED') THEN ended_at END,0
FROM transfer_demo WHERE kind='GIFT' OR outcome='SOLD' ON CONFLICT (id) DO NOTHING;
INSERT INTO ticket_transfer_members (transfer_id,ticket_id,ticket_type_id,showtime_id,ticket_type_name,original_price,sold)
SELECT key||':transfer',ticket_id,ticket_type_id,showtime_id,tier,original_price,outcome='SOLD'
FROM transfer_demo d WHERE (kind='GIFT' OR outcome='SOLD') AND NOT EXISTS (
    SELECT 1 FROM ticket_transfer_members m WHERE m.transfer_id=d.key||':transfer' AND m.ticket_id=d.ticket_id);
INSERT INTO seller_settlements (id,marketplace_transaction_id,seller_id,currency,gross_amount,platform_fee,net_amount,
    status,eligible_at,version,created_at,updated_at)
SELECT key||':settlement',key||':transaction',sender_subject,'VND',price,round(price*.05),price-round(price*.05),
    'PENDING_SETTLEMENT',ended_at,0,ended_at,ended_at
FROM transfer_demo WHERE outcome='SOLD' ON CONFLICT (id) DO NOTHING;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif

\connect ticket_db
BEGIN;
SET LOCAL TIME ZONE 'Asia/Ho_Chi_Minh';
CREATE TEMP TABLE transfer_demo ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(:'rows'::jsonb)
 AS r(key text,ticket_id text,booking_id text,kind text,outcome text,price numeric,sender_id text,sender_subject text,
     recipient_subject text,started_at timestamptz,ended_at timestamptz);
SELECT count(*) FROM (
    SELECT t.id FROM tickets t JOIN transfer_demo d ON d.ticket_id=t.id FOR UPDATE OF t
) locked;
DO $$ BEGIN
    IF EXISTS (
        SELECT 1 FROM transfer_demo d JOIN tickets t ON t.id=d.ticket_id
        WHERE t.booking_id <> d.booking_id OR (
            NOT EXISTS (SELECT 1 FROM ticket_operations op WHERE op.operation_id=d.key||':transfer' AND op.state='TRANSFERRED')
            AND (t.status<>'VALID' OR t.used_at IS NOT NULL OR t.lock_operation_id IS NOT NULL
                 OR t.acquisition_type IS DISTINCT FROM 'PRIMARY' OR t.owner_id NOT IN (d.sender_id,d.sender_subject)))) THEN
        RAISE EXCEPTION 'A demo ticket changed during preparation; reconcile it before retrying';
    END IF;
END $$;
INSERT INTO ticket_operations (id,operation_id,saga_id,ticket_id,actor_id,expected_owner_id,purpose,state,version,
    created_at,updated_at)
SELECT key||':lock',key||':saga',key||':saga',ticket_id,sender_subject,sender_subject,kind,
    CASE WHEN outcome IN ('SOLD','COMPLETED') THEN 'LOCKED' ELSE 'RELEASED' END,0,
    started_at,CASE WHEN outcome IN ('SOLD','COMPLETED') THEN started_at ELSE ended_at END
FROM transfer_demo ON CONFLICT (id) DO NOTHING;
WITH moved AS (
    UPDATE tickets t SET owner_id=d.recipient_subject, acquisition_type=d.kind,
        transfer_purchase_reference=CASE WHEN d.kind='RESALE' THEN 'RSL-'||d.key||':transaction' END,
        purchase_price=CASE WHEN d.kind='RESALE' THEN d.price ELSE 0 END,
        gift_transfer_count=t.gift_transfer_count+CASE WHEN d.kind='GIFT' THEN 1 ELSE 0 END,
        qr_version=coalesce(t.qr_version,0)+1, qr_code_hash=gen_random_uuid()::text,
        version=coalesce(t.version,0)+1
    FROM transfer_demo d
    WHERE t.id=d.ticket_id AND t.booking_id=d.booking_id AND d.outcome IN ('SOLD','COMPLETED')
      AND NOT EXISTS (SELECT 1 FROM ticket_operations op WHERE op.operation_id=d.key||':transfer')
    RETURNING t.id
)
INSERT INTO ticket_operations (id,operation_id,saga_id,ticket_id,actor_id,expected_owner_id,purpose,state,version,
    created_at,updated_at)
SELECT d.key||':transfer',d.key||':transfer',CASE WHEN d.kind='RESALE' THEN d.key||':purchase' ELSE d.key||':saga' END,
    d.ticket_id,d.sender_subject,d.sender_subject,d.kind,'TRANSFERRED',0,d.ended_at,d.ended_at
FROM transfer_demo d JOIN moved m ON m.id=d.ticket_id;
\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif
