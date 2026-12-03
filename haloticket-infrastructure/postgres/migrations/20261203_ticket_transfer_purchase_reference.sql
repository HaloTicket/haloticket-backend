-- Áp dụng cho ticket_db. Giữ liên kết với đơn phát hành gốc và lưu riêng mã giao dịch bán lại.
ALTER TABLE public.tickets ADD COLUMN IF NOT EXISTS transfer_purchase_reference varchar(255);

-- Luồng bán lại cũ từng ghi mã giao dịch vào booking_id. Chỉ khôi phục đơn gốc
-- khi khóa phát hành vẫn chứa mã đơn và khớp với hạng vé.
WITH original_orders AS (
    SELECT id, booking_id AS resale_reference,
           regexp_replace(issue_key, ':[^:]+:[0-9]+$', '') AS original_order
    FROM public.tickets
    WHERE booking_id LIKE 'RSL-%'
      AND acquisition_type IN ('RESALE', 'GIFT')
      AND split_part(issue_key, ':', -2) = ticket_type_id
      AND issue_key ~ ':[^:]+:[0-9]+$'
)
UPDATE public.tickets t
SET booking_id = source.original_order,
    transfer_purchase_reference = CASE WHEN t.acquisition_type = 'RESALE' THEN source.resale_reference END,
    version = coalesce(t.version, 0) + 1
FROM original_orders source
WHERE t.id = source.id
  AND source.original_order <> ''
  AND source.original_order NOT LIKE 'RSL-%';
