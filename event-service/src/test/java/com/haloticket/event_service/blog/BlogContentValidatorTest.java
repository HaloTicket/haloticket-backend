package com.haloticket.event_service.blog;

import com.haloticket.event_service.blog.service.BlogContentValidator;
import com.haloticket.event_service.blog.service.BlogException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kiểm thử bộ kiểm tra JSON Tiptap của Blog: node/mark hợp lệ, chống XSS/HTML thô,
 * giới hạn cấu trúc và lọc block ẩn trên giao diện công khai.
 */
class BlogContentValidatorTest {

    private final BlogContentValidator validator = new BlogContentValidator();

    @Test
    void acceptsValidDocumentWithSupportedNodesAndMarks() {
        Map<String, Object> doc = Map.of(
                "type", "doc",
                "content", List.of(
                        Map.of("type", "heading", "attrs", Map.of("level", 2, "textAlign", "left"),
                                "content", List.of(Map.of("type", "text", "text", "Giới thiệu sự kiện"))),
                        Map.of("type", "paragraph",
                                "content", List.of(
                                        Map.of("type", "text", "text", "Xem chi tiết tại ", "marks", List.of(Map.of("type", "bold"))),
                                        Map.of("type", "text", "text", "HaloTicket", "marks", List.of(
                                                Map.of("type", "link", "attrs", Map.of("href", "https://haloticket.vn/events", "target", "_blank", "rel", "noopener noreferrer")),
                                                Map.of("type", "italic"))),
                                        Map.of("type", "hardBreak"),
                                        Map.of("type", "text", "text", "Liên hệ", "marks", List.of(
                                                Map.of("type", "underline"),
                                                Map.of("type", "strike"),
                                                Map.of("type", "link", "attrs", Map.of("href", "mailto:support@haloticket.vn")))))),
                        Map.of("type", "bulletList", "content", List.of(
                                Map.of("type", "listItem", "content", List.of(
                                        Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Mục một"))))))),
                        Map.of("type", "orderedList", "attrs", Map.of("start", 1, "type", "1"), "content", List.of(
                                Map.of("type", "listItem", "content", List.of(
                                        Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Bước một"))))))),
                        Map.of("type", "blockquote", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Trích dẫn"))))),
                        Map.of("type", "horizontalRule"),
                        Map.of("type", "table", "content", List.of(
                                Map.of("type", "tableRow", "content", List.of(
                                        Map.of("type", "tableHeader", "attrs", Map.of("colspan", 1, "rowspan", 1),
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Cột"))))),
                                        Map.of("type", "tableCell",
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Giá trị"))))))))),
                        Map.of("type", "image", "attrs", Map.of("mediaId", "media-01", "alt", "Ảnh sân khấu", "caption", "Đêm nhạc")),
                        Map.of("type", "eventCard", "attrs", Map.of("eventId", "evt-01"))
                )
        );

        BlogContentValidator.Analysis analysis = validator.validate(doc);

        assertThat(analysis.wordCount()).isGreaterThan(10);
        assertThat(analysis.readingTime()).isEqualTo(1);
        assertThat(analysis.mediaIds()).containsExactly("media-01");
        assertThat(analysis.eventIds()).containsExactly("evt-01");
        assertThat(analysis.json()).contains("\"type\":\"doc\"");
    }

    @Test
    void rejectsUnsafeNodesHtmlSchemesBase64AndStrayFields() {
        // HTML thô trong văn bản
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "<script>alert(1)</script>"))))));

        // Node không nằm trong danh sách cho phép
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "iframe", "attrs", Map.of("src", "https://evil.example")))));

        // Heading ngoài phạm vi H2-H4
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "heading", "attrs", Map.of("level", 1),
                        "content", List.of(Map.of("type", "text", "text", "H1 bị cấm"))))));

        // Link scheme nguy hiểm
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "paragraph", "content", List.of(
                        Map.of("type", "text", "text", "Click", "marks", List.of(
                                Map.of("type", "link", "attrs", Map.of("href", "javascript:alert(1)")))))))));
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "paragraph", "content", List.of(
                        Map.of("type", "text", "text", "Click", "marks", List.of(
                                Map.of("type", "link", "attrs", Map.of("href", "data:text/html;base64,PHNjcmlwdD4=")))))))));

        // Ảnh dùng src/base64 thay vì mediaId
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "image", "attrs", Map.of("src", "data:image/png;base64,AAAA")))));

        // Thuộc tính text lậu trên node container
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "horizontalRule", "text", "lậu"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void forPublicStripsInvisibleEventCardsAndUnresolvableImagesWithoutMutatingSource() {
        Map<String, Object> doc = Map.of(
                "type", "doc",
                "content", List.of(
                        Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Nội dung chính"))),
                        Map.of("type", "image", "attrs", Map.of("mediaId", "media-ok")),
                        Map.of("type", "image", "attrs", Map.of("mediaId", "media-missing")),
                        Map.of("type", "eventCard", "attrs", Map.of("eventId", "evt-live")),
                        Map.of("type", "eventCard", "attrs", Map.of("eventId", "evt-cancelled"))
                )
        );
        String stored = validator.validate(doc).json();

        Map<String, Object> rendered = (Map<String, Object>) validator.forPublic(
                stored,
                id -> "evt-live".equals(id),
                id -> "media-ok".equals(id));
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) rendered.get("content");

        assertThat(blocks).hasSize(3);
        assertThat(blocks).extracting(b -> b.get("type")).containsExactly("paragraph", "image", "eventCard");
        // Bản JSON gốc trong DB vẫn giữ đủ 5 block
        assertThat(stored).contains("media-missing").contains("evt-cancelled");
    }

    @Test
    void acceptsTiptapTableAlignAndLinkTitleAndRejectsInvalidValues() {
        Map<String, Object> headerNullAlign = new java.util.LinkedHashMap<>();
        headerNullAlign.put("colspan", 1);
        headerNullAlign.put("rowspan", 1);
        headerNullAlign.put("colwidth", null);
        headerNullAlign.put("align", null);

        Map<String, Object> headerRightAlign = new java.util.LinkedHashMap<>();
        headerRightAlign.put("colspan", 1);
        headerRightAlign.put("rowspan", 1);
        headerRightAlign.put("colwidth", null);
        headerRightAlign.put("align", "right");

        Map<String, Object> linkAttrsNullTitle = new java.util.LinkedHashMap<>();
        linkAttrsNullTitle.put("href", "https://haloticket.vn");
        linkAttrsNullTitle.put("target", "_blank");
        linkAttrsNullTitle.put("rel", "noopener noreferrer");
        linkAttrsNullTitle.put("class", null);
        linkAttrsNullTitle.put("title", null);

        Map<String, Object> doc = Map.of(
                "type", "doc",
                "content", List.of(
                        Map.of("type", "table", "content", List.of(
                                Map.of("type", "tableRow", "content", List.of(
                                        Map.of("type", "tableHeader", "attrs", headerNullAlign,
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Hạng vé"))))),
                                        Map.of("type", "tableHeader", "attrs", headerRightAlign,
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Giá vé"))))))),
                                Map.of("type", "tableRow", "content", List.of(
                                        Map.of("type", "tableCell", "attrs", headerNullAlign,
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "VIP"))))),
                                        Map.of("type", "tableCell", "attrs", headerRightAlign,
                                                "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "1.299.000đ"))))))))),
                        Map.of("type", "paragraph", "content", List.of(
                                Map.of("type", "text", "text", "HaloTicket", "marks", List.of(
                                        Map.of("type", "link", "attrs", linkAttrsNullTitle),
                                        Map.of("type", "link", "attrs", Map.of("href", "https://haloticket.vn", "title", "Trang chủ"))))))
                )
        );
        // Note: two link marks on one text node is rejected by duplicate-mark rule; test title separately below
        Map<String, Object> validDoc = Map.of(
                "type", "doc",
                "content", List.of(
                        doc.get("content") instanceof List<?> l ? l.get(0) : Map.of(),
                        Map.of("type", "paragraph", "content", List.of(
                                Map.of("type", "text", "text", "HaloTicket", "marks", List.of(
                                        Map.of("type", "link", "attrs", linkAttrsNullTitle))),
                                Map.of("type", "text", "text", " Đặt vé", "marks", List.of(
                                        Map.of("type", "link", "attrs", Map.of("href", "https://haloticket.vn", "title", "Trang chủ"))))))
                )
        );

        BlogContentValidator.Analysis analysis = validator.validate(validDoc);
        assertThat(analysis.text()).contains("Hạng vé").contains("1.299.000đ");

        // align không hợp lệ bị từ chối
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "table", "content", List.of(
                        Map.of("type", "tableRow", "content", List.of(
                                Map.of("type", "tableCell", "attrs", Map.of("align", "diagonal"),
                                        "content", List.of(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "x"))))))))))));

        // HTML trong title của link bị từ chối
        assertInvalid(Map.of("type", "doc", "content", List.of(
                Map.of("type", "paragraph", "content", List.of(
                        Map.of("type", "text", "text", "x", "marks", List.of(
                                Map.of("type", "link", "attrs", Map.of("href", "https://haloticket.vn", "title", "<b>xss</b>")))))))));
    }

    private void assertInvalid(Object doc) {
        assertThatThrownBy(() -> validator.validate(doc))
                .isInstanceOf(BlogException.class)
                .extracting(e -> ((BlogException) e).getCode())
                .isEqualTo("BLOG_CONTENT_INVALID");
    }
}
