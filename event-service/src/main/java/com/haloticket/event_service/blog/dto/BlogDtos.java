package com.haloticket.event_service.blog.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Cấu trúc request và response của Blog API. Không bao giờ trả trực tiếp JPA entity ra ngoài; mọi mốc thời gian dùng chuẩn ISO-8601 UTC. */
public final class BlogDtos {
    private BlogDtos() {}

    /** Khung phản hồi chuẩn của hệ thống {status, message, data}. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ApiResponse<T>(int status, String message, T data) {
        public static <T> ApiResponse<T> ok(T data) {
            return new ApiResponse<>(200, "OK", data);
        }

        public static <T> ApiResponse<T> created(T data) {
            return new ApiResponse<>(201, "CREATED", data);
        }
    }

    /** Danh mục hoặc thẻ (tag) hiển thị công khai. */
    public record Term(String id, String name, String slug) {}

    /** Thông tin tác giả: type là ADMIN (bài chính thức HaloTicket) hoặc ORGANIZER. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Author(String name, String avatarUrl, String type, String organizerProfileId) {}

    /** Dạng thẻ tóm tắt dùng cho danh sách công khai. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostSummary(String id, String slug, String title, String excerpt, String thumbnail, String coverImage,
                              Term category, Author author, List<Term> tags, Instant publishedAt, int readingTime,
                              long viewCount, boolean isFeatured, List<String> relatedEventIds) {}

    /** Chi tiết bài viết công khai: gồm các trường tóm tắt, nội dung JSON đã lọc, bản đồ media và dữ liệu sidebar. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostDetail(String id, String slug, String title, String excerpt, String thumbnail, String coverImage,
                             Term category, Author author, List<Term> tags, Instant publishedAt, int readingTime,
                             long viewCount, boolean isFeatured, List<String> relatedEventIds,
                             Object content, Map<String, String> media, String coverAlt, String coverCaption,
                             Instant updatedAt, String seoTitle, String seoDescription,
                             List<PostSummary> relatedPosts, List<PostSummary> popularPosts) {}

    /** Phản hồi danh sách công khai. page bắt đầu từ 0 theo quy ước Spring Data. */
    public record PostList(List<PostSummary> posts, List<PostSummary> featured, List<String> relatedEventIds,
                           int page, int size, long totalElements, int totalPages, boolean hasNext) {}

    /** Phản hồi ghi nhận lượt xem bài viết công khai. */
    public record ViewRecordResponse(String slug, long viewCount, boolean counted) {}

    /** Phản hồi tải ảnh Blog cho khu vực quản trị; url là liên kết S3 công khai dùng chung. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MediaUploadResponse(String id, String url, String mimeType, long fileSize, Integer width, Integer height,
                                      String originalFilename, Instant expiresAt) {}

    /** Phản hồi tra cứu URL S3 công khai cho ảnh quản trị/bản nháp. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MediaUrlResponse(String id, String url, Instant expiresAt) {}

    /** Một phiên bản nội dung hiển thị ở API quản trị (BTC sở hữu, thành viên có quyền, Admin). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Revision(String id, String postId, int versionNumber, Long version, String status, String title,
                           String excerpt, Object content, String categoryId, List<String> tagIds,
                           List<String> relatedEventIds, String coverMediaId, String coverAlt, String coverCaption,
                           String seoTitle, String seoDescription, int readingTime, String rejectionReason,
                           String createdBy, Instant submittedAt, String reviewedBy, Instant reviewedAt,
                           Instant createdAt, Instant updatedAt, Boolean featuredRequested) {}

    /** Góc nhìn quản trị của bài viết: trạng thái công khai và phiên bản đang chỉnh sửa, kèm bản đồ URL media ngắn hạn. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ManagePost(String id, String slug, String status, String authorType, String authorId, String organizerId,
                             String publishedRevisionId, Revision latestRevision, Revision publishedRevision,
                             long viewCount, boolean featured, Integer featuredOrder, Instant publishedAt,
                             Instant createdAt, Instant updatedAt, boolean hasPendingRevision,
                             Map<String, String> media, Author author, String organizerProfileId, RiskSummary risk) {
        public ManagePost withRisk(RiskSummary summary) {
            return new ManagePost(id, slug, status, authorType, authorId, organizerId, publishedRevisionId, latestRevision,
                    publishedRevision, viewCount, featured, featuredOrder, publishedAt, createdAt, updatedAt, hasPendingRevision,
                    media, author, organizerProfileId, summary);
        }
    }

    /** Một dòng lịch sử kiểm duyệt / thay đổi trạng thái. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuditEntry(String id, String postId, String revisionId, String action, String previousStatus,
                             String newStatus, String performedBy, String reason, Instant createdAt,
                             String riskLevel, Integer riskScore, String rulesetVersion, Integer riskAttempt,
                             String errorCode, String overrideReason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RiskSummary(String revisionId, RiskStatus status, @JsonProperty("risk_level") RiskLevel riskLevel,
                              @JsonProperty("risk_score") Integer riskScore, Boolean complete,
                              @JsonProperty("assessed_at") Instant assessedAt,
                              @JsonProperty("ruleset_version") String rulesetVersion) {
        public static RiskSummary unscored(String revisionId) {
            return new RiskSummary(revisionId, RiskStatus.UNSCORED, null, null, null, null, null);
        }
    }

    /** Một dòng trong hàng chờ kiểm duyệt của Admin. requestType là NEW_POST hoặc EDIT. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ModerationItem(String revisionId, String postId, String slug, int versionNumber, Long version, String title,
                                 String excerpt, String coverMediaId, String categoryId, String authorId, String organizerId,
                                 List<String> relatedEventIds, Instant submittedAt, String requestType,
                                 String postStatus, String organizerName, Boolean featuredRequested, RiskSummary risk) {}

    /** Toàn bộ thông tin Admin cần để duyệt một phiên bản đang chờ, kèm bản đồ URL media ngắn hạn để xem trước. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ModerationDetail(ManagePost post, Revision revision, Revision publishedRevision, List<AuditEntry> history,
                                   Map<String, String> media, String submittedByName) {}

    /** Cấu trúc trang theo chuẩn Spring Data ({content,totalElements,totalPages,size,number,...}). */
    public record SpringPage<T>(List<T> content, long totalElements, int totalPages, int size, int number,
                                int numberOfElements, boolean first, boolean last, boolean empty) {}

    /** Bộ đếm thống kê nhanh cho phần đầu trang quản trị. */
    public record Stats(long total, long published, long pendingReview, long draft, long rejected, long unpublished,
                        long totalViews) {}

    /**
     * Dữ liệu tạo mới và lưu nháp (PATCH). Khi tạo mới chỉ dùng các trường nội dung; khi PATCH bắt buộc truyền
     * expectedRevisionId và expectedVersion. Trường null giữ nguyên giá trị cũ; chuỗi rỗng "" để xóa trường tùy chọn;
     * mảng rỗng [] để xóa danh sách tagIds hoặc relatedEventIds.
     */
    public record DraftRequest(String expectedRevisionId, Long expectedVersion, String title, String excerpt, Object content,
                               String categoryId, List<String> tagIds, List<String> relatedEventIds, String coverMediaId,
                               String coverAlt, String coverCaption, String seoTitle, String seoDescription,
                               String organizerProfileId, Boolean featuredRequested) {}

    /** Dữ liệu đầu vào cho các thao tác submit, withdraw, publish và unpublish. */
    public record ActionRequest(String expectedRevisionId, Long expectedVersion, String reason) {}

    public record DetachTermsRequest(String expectedRevisionId, Long expectedVersion, boolean category, boolean tags) {}

    /** Dữ liệu đầu vào cho duyệt/từ chối; expectedVersion là version của revision đang xem, reason bắt buộc khi từ chối. */
    public record ModerationRequest(Long expectedVersion, String reason, Boolean featured, Object confirmHighRisk,
                                    Object overrideReason, Boolean requestChanges) {
        public ModerationRequest(Long expectedVersion, String reason, Boolean featured) {
            this(expectedVersion, reason, featured, null, null, null);
        }
        public ModerationRequest(Long expectedVersion, String reason, Boolean featured, Object confirmHighRisk,
                                 Object overrideReason) {
            this(expectedVersion, reason, featured, confirmHighRisk, overrideReason, null);
        }
    }

    /** Dữ liệu đầu vào cho PATCH đánh dấu bài viết nổi bật. */
    public record FeaturedRequest(boolean featured, Integer featuredOrder) {}

    /** Dữ liệu tạo/cập nhật danh mục hoặc tag (description, displayOrder, active chỉ dùng cho danh mục). */
    public record TermRequest(String name, String slug, String description, Integer displayOrder, Boolean active) {}

    /** Dữ liệu danh mục ở khu vực Admin. */
    public record CategoryAdmin(String id, String name, String slug, String description, int displayOrder, boolean active, Long postCount, Instant updatedAt) {}

    /** Dữ liệu thẻ ở khu vực Admin kèm mốc cập nhật gần nhất. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TagAdmin(String id, String name, String slug, Instant updatedAt) {}
}
