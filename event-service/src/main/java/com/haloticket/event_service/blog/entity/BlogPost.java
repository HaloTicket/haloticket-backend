package com.haloticket.event_service.blog.entity;

import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Định danh và vòng đời công khai của bài viết. Nội dung, danh mục, tag, sự kiện và ảnh bìa nằm ở {@link BlogRevision}
 * nên bản chỉnh sửa chưa duyệt không bao giờ lộ ra Customer: API công khai chỉ đọc theo {@code publishedRevisionId}.
 * {@code organizerId} là mã chủ sở hữu từ user-service (null với bài chính thức Admin) và không đổi sau khi tạo.
 */
@Entity
@Table(name = "blog_posts",
        uniqueConstraints = @UniqueConstraint(name = "uk_blog_posts_slug", columnNames = "slug"),
        indexes = {
                @Index(name = "idx_blog_posts_status", columnList = "status"),
                @Index(name = "idx_blog_posts_organizer", columnList = "organizer_id"),
                @Index(name = "idx_blog_posts_author", columnList = "author_id"),
                @Index(name = "idx_blog_posts_published_at", columnList = "published_at")
        })
@Getter
@Setter
@NoArgsConstructor
public class BlogPost {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(nullable = false, length = 160, updatable = false)
    private String slug;

    @Column(name = "author_id", nullable = false, updatable = false)
    private String authorId;

    @Enumerated(EnumType.STRING)
    @Column(name = "author_type", nullable = false, length = 16, updatable = false)
    private AuthorType authorType;

    @Column(name = "organizer_id", updatable = false)
    private String organizerId;

    @Column(name = "organizer_profile_id")
    private String organizerProfileId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PostStatus status;

    @Column(name = "published_revision_id")
    private String publishedRevisionId;

    @Column(name = "latest_revision_id")
    private String latestRevisionId;

    @Column(name = "is_featured", nullable = false)
    private boolean featured;

    @Column(name = "featured_order")
    private Integer featuredOrder;

    @Column(name = "view_count", nullable = false)
    private long viewCount;

    @Column(name = "published_at")
    private LocalDateTime publishedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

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
