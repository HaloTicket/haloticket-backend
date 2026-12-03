package com.haloticket.event_service.blog.model;

/** Tập hợp enum của module Blog. Vòng đời bài viết và trạng thái phiên bản được tách riêng có chủ đích. */
public final class BlogModel {
    private BlogModel() {}

    /** Vòng đời công khai của bài viết. Chỉ bài ở trạng thái PUBLISHED mới hiển thị cho Customer. */
    public enum PostStatus { DRAFT, PUBLISHED, UNPUBLISHED, ARCHIVED }

    /** Trạng thái của từng phiên bản nội dung. Bài đang PUBLISHED vẫn có thể có phiên bản mới PENDING_REVIEW hoặc REJECTED. */
    public enum RevisionStatus { DRAFT, PENDING_REVIEW, APPROVED, REJECTED, WITHDRAWN, SUPERSEDED }

    /** Nguồn tạo bài viết: bài chính thức nền tảng (ADMIN) hoặc Ban tổ chức (ORGANIZER). */
    public enum AuthorType { ADMIN, ORGANIZER }

    /** Các hành động kiểm duyệt và thay đổi trạng thái được ghi vào blog_moderation_logs. */
    public enum Action {
        CREATE, SUBMIT, WITHDRAW, APPROVE, REJECT, REQUEST_CHANGES, PUBLISH, UNPUBLISH, ARCHIVE, RESTORE, FEATURE, UNFEATURE, DETACH_TERMS,
        RISK_QUEUED, RISK_STARTED, RISK_COMPLETED, RISK_RECHECKED, RISK_FAILED
    }

    public enum RiskStatus { UNSCORED, QUEUED, RUNNING, COMPLETE, FAILED }

    public enum RiskLevel { LOW, MEDIUM, HIGH }

    /** Trạng thái tệp ảnh tải lên; chỉ media READY mới được phiên bản bài viết tham chiếu. */
    public enum MediaStatus { PENDING, READY, REJECTED, DELETED }
}
