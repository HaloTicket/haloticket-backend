package com.haloticket.event_service.blog.entity;

import com.haloticket.event_service.blog.model.BlogModel.Action;
import com.haloticket.event_service.blog.model.BlogModel.MediaStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Các bảng phụ của module Blog: lịch sử kiểm duyệt và metadata hình ảnh. */
public final class BlogAuxiliary {
    private BlogAuxiliary() {}

    /**
     * Dòng lịch sử chỉ ghi thêm (append-only). Với thao tác cấp phiên bản, previous/new status lưu trạng thái phiên bản;
     * với thao tác cấp bài viết (UNPUBLISH, FEATURE, ...), lưu trạng thái bài viết.
     */
    @Entity(name = "BlogModerationLog")
    @Table(name = "blog_moderation_logs", indexes = {
            @Index(name = "idx_blog_logs_post", columnList = "post_id,created_at"),
            @Index(name = "idx_blog_logs_revision", columnList = "revision_id")})
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ModerationLog {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(name = "post_id", nullable = false)
        private String postId;
        @Column(name = "revision_id")
        private String revisionId;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 16)
        private Action action;
        @Column(name = "previous_status", length = 16)
        private String previousStatus;
        @Column(name = "new_status", length = 16)
        private String newStatus;
        @Column(name = "performed_by", nullable = false)
        private String performedBy;
        @Column(columnDefinition = "TEXT")
        private String reason;
        @Column(name = "risk_level", length = 16)
        private String riskLevel;
        @Column(name = "risk_score")
        private Integer riskScore;
        @Column(name = "ruleset_version", length = 100)
        private String rulesetVersion;
        @Column(name = "risk_attempt")
        private Integer riskAttempt;
        @Column(name = "error_code", length = 64)
        private String errorCode;
        @Column(name = "override_reason", columnDefinition = "TEXT")
        private String overrideReason;
        @Column(name = "created_at", updatable = false)
        private LocalDateTime createdAt;

        @PrePersist
        void onCreate() {
            createdAt = LocalDateTime.now();
        }
    }

    /**
     * Metadata của ảnh Blog lưu trên S3 công khai dùng chung. Chỉ lưu {@code objectKey}.
     */
    @Entity(name = "BlogMedia")
    @Table(name = "blog_media", indexes = @Index(name = "idx_blog_media_uploader", columnList = "uploaded_by"))
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Media {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(name = "object_key", nullable = false, length = 500)
        private String objectKey;
        @Column(name = "original_filename", length = 255)
        private String originalFilename;
        @Column(name = "mime_type", length = 100)
        private String mimeType;
        @Column(name = "file_size")
        private Long fileSize;
        private Integer width;
        private Integer height;
        @Column(name = "uploaded_by", nullable = false)
        private String uploadedBy;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 16)
        private MediaStatus status;
        @Column(name = "created_at", updatable = false)
        private LocalDateTime createdAt;

        @PrePersist
        void onCreate() {
            createdAt = LocalDateTime.now();
            if (status == null) status = MediaStatus.PENDING;
        }
    }
}
