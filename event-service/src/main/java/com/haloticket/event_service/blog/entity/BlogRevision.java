package com.haloticket.event_service.blog.entity;

import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * Một phiên bản nội dung bài viết. {@code contentJson} là tài liệu Tiptap JSON đã xác thực (JSONB trên PostgreSQL)
 * và là nguồn dữ liệu duy nhất; {@code contentText}/{@code searchText} được sinh từ đó. Phiên bản APPROVED là bất biến.
 */
@Entity
@Table(name = "blog_post_revisions",
        uniqueConstraints = @UniqueConstraint(name = "uk_blog_revision_post_version", columnNames = {"post_id", "version_number"}),
        indexes = {
                @Index(name = "idx_blog_revisions_post", columnList = "post_id"),
                @Index(name = "idx_blog_revisions_status_submitted", columnList = "revision_status,submitted_at"),
                @Index(name = "idx_blog_revisions_category", columnList = "category_id")
        })
@Getter
@Setter
@NoArgsConstructor
public class BlogRevision {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "post_id", nullable = false, updatable = false)
    private String postId;

    @Column(name = "version_number", nullable = false, updatable = false)
    private int versionNumber;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(length = 500)
    private String excerpt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "content_json", nullable = false)
    private String contentJson;

    @Column(name = "content_text", columnDefinition = "TEXT")
    private String contentText;

    @Column(name = "search_text", columnDefinition = "TEXT")
    private String searchText;

    @Column(name = "cover_media_id")
    private String coverMediaId;

    @Column(name = "cover_alt", length = 300)
    private String coverAlt;

    @Column(name = "cover_caption", length = 500)
    private String coverCaption;

    @Column(name = "category_id")
    private String categoryId;

    @Column(name = "featured_requested")
    private Boolean featuredRequested;

    @Column(name = "seo_title", length = 200)
    private String seoTitle;

    @Column(name = "seo_description", length = 320)
    private String seoDescription;

    @Column(name = "reading_time", nullable = false)
    private int readingTime;

    @Enumerated(EnumType.STRING)
    @Column(name = "revision_status", nullable = false, length = 16)
    private RevisionStatus status;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(name = "submitted_at")
    private LocalDateTime submittedAt;

    @Column(name = "reviewed_by")
    private String reviewedBy;

    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    @Column(name = "rejection_reason", columnDefinition = "TEXT")
    private String rejectionReason;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Optimistic lock; this is the {@code expectedVersion} clients send back. */
    @Version
    private Long version;

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
