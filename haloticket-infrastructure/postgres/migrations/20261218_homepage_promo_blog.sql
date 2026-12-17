-- Áp dụng trên event_db sau migration Blog. Cập nhật đúng ba khối quảng cáo đã có.
BEGIN;

CREATE TEMP TABLE homepage_promo_campaigns ON COMMIT DROP AS
SELECT * FROM (VALUES
 ('green-sm', 'Ads GreenSM', 'GREEN SM | HALOTICKET', 'uu-dai-green-sm-di-su-kien',
  'Đi sự kiện cùng Green SM: cách kiểm tra ưu đãi đến 50.000 đồng',
  'Xem cách kiểm tra ưu đãi di chuyển Green SM và lên kế hoạch đến địa điểm tổ chức sự kiện.',
  'Khi đã chọn được sự kiện trên HaloTicket, hãy mở mục thông tin vé để xem địa chỉ, cổng vào và giờ mở cửa. Chọn điểm đón ở nơi dễ dừng xe, nhất là khi địa điểm tổ chức có nhiều cổng.',
  'Banner giới thiệu mức ưu đãi đến 50.000 đồng. Trước khi đặt chuyến, mở ứng dụng Green SM, nhập hành trình rồi kiểm tra mục ưu đãi. Ứng dụng sẽ hiển thị dịch vụ đủ điều kiện và số tiền thực tế được giảm nếu ưu đãi áp dụng cho chuyến của bạn.',
  'Kiểm tra lại điểm đón và giá sau giảm trước khi đặt. Với sự kiện đông người, bạn có thể hẹn điểm đón khi ra về cách cổng chính một đoạn ngắn để dễ gặp tài xế.'),
 ('vib-visa', 'Ads VIB', 'VIB | HALOTICKET', 'uu-dai-mo-the-vib-visa-mua-ve',
  'Mở thẻ VIB Visa để mua vé sự kiện: những điều cần kiểm tra',
  'Đọc điều kiện ưu đãi mở thẻ VIB Visa trước khi đăng ký hoặc thanh toán vé trên HaloTicket.',
  'Banner giới thiệu ưu đãi 500.000 đồng khi mở thẻ mới. Trước khi đăng ký, kiểm tra trên kênh chính thức của VIB để biết loại thẻ áp dụng, điều kiện dành cho khách hàng mới, phí và các giao dịch cần thực hiện để nhận ưu đãi.',
  'Khi mua vé, kiểm tra phương thức thanh toán và tổng tiền trên trang thanh toán HaloTicket. Ưu đãi mở thẻ và ưu đãi áp dụng trực tiếp cho đơn hàng có thể có điều kiện riêng. Chỉ xác nhận giao dịch khi thông tin đã đúng.',
  'Không gửi mã OTP hoặc thông tin thẻ qua tin nhắn, bình luận hay đường dẫn lạ. Giữ xác nhận mua vé để tra cứu nếu cần hỗ trợ.'),
 ('shopeepay', 'Ads ShopeePay', 'SHOPEEPAY | HALOTICKET', 'uu-dai-shopeepay-mua-ve',
  'Săn vé trên HaloTicket: cách kiểm tra ưu đãi ShopeePay',
  'Kiểm tra voucher ShopeePay, mức giảm thực tế và số tiền cần thanh toán cho đơn vé.',
  'Banner giới thiệu mức giảm đến 50.000 đồng. Chọn sự kiện và loại vé bạn muốn mua, sau đó kiểm tra ShopeePay có xuất hiện trong danh sách phương thức thanh toán của đơn hàng hay không.',
  'Nếu phương thức này khả dụng, xem voucher trong ShopeePay và đọc điều kiện trước khi xác nhận. Kiểm tra đơn tối thiểu, lượt sử dụng, thời hạn và tổng tiền sau giảm hiển thị trên màn hình.',
  'Sau khi thanh toán, quay lại HaloTicket và kiểm tra trạng thái đơn trong mục Vé của tôi. Nếu ví đã trừ tiền mà đơn đang chờ, hãy giữ mã giao dịch để tra cứu trước khi thanh toán lại.')
) AS c(image, section_title, partner, slug, post_title, excerpt, intro, steps, note);

-- Mã người dùng của tài khoản biên tập mặc định trong dữ liệu khởi tạo HaloTicket.
INSERT INTO blog_posts (id, slug, author_id, author_type, status, published_at, created_at, updated_at, version)
SELECT 'promo-' || slug, slug, '11111111-1111-1111-1111-111111111111', 'ADMIN', 'PUBLISHED', now(), now(), now(), 0
FROM homepage_promo_campaigns
ON CONFLICT (slug) DO NOTHING;

INSERT INTO blog_post_revisions (
    id, post_id, version_number, title, excerpt, content_json, content_text, search_text,
    seo_title, seo_description, reading_time, revision_status, created_by, reviewed_by, reviewed_at,
    created_at, updated_at, version
)
SELECT p.id || '-v1', p.id, 1, c.post_title, c.excerpt,
       jsonb_build_object('type', 'doc', 'content', (
           SELECT jsonb_agg(jsonb_build_object('type', 'paragraph', 'content',
                   jsonb_build_array(jsonb_build_object('type', 'text', 'text', body))) ORDER BY ordinal)
           FROM unnest(ARRAY[c.intro, c.steps, c.note]) WITH ORDINALITY AS paragraphs(body, ordinal)
       )),
       concat_ws(E'\n', c.intro, c.steps, c.note),
       concat_ws(' ', c.post_title, c.excerpt, c.intro, c.steps, c.note),
       c.post_title, c.excerpt, 2, 'APPROVED', p.author_id, p.author_id, now(), now(), now(), 0
FROM homepage_promo_campaigns c
JOIN blog_posts p ON p.slug = c.slug AND p.id = 'promo-' || c.slug
WHERE p.latest_revision_id IS NULL AND p.status = 'PUBLISHED'
ON CONFLICT (post_id, version_number) DO NOTHING;

UPDATE blog_posts p
SET published_revision_id = r.id, latest_revision_id = r.id
FROM blog_post_revisions r, homepage_promo_campaigns c
WHERE p.id = 'promo-' || c.slug AND r.id = p.id || '-v1'
  AND p.latest_revision_id IS NULL AND p.status = 'PUBLISHED';

UPDATE event_section_configs s
SET ads_image_url = '/ads/' || c.image || '.png',
    ads_subtitle = c.partner, ads_description = c.excerpt,
    ads_button_text = 'Xem chi tiết', ads_button_url = '/blog/' || c.slug
FROM homepage_promo_campaigns c
JOIN blog_posts p ON p.slug = c.slug AND p.status = 'PUBLISHED'
    AND p.published_revision_id IS NOT NULL AND p.deleted_at IS NULL
WHERE lower(s.type) = 'ads' AND s.title = c.section_title;

COMMIT;
