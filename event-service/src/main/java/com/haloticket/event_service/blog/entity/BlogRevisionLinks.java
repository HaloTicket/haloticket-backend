package com.haloticket.event_service.blog.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Tập hợp hai bảng liên kết của phiên bản Blog (tag và sự kiện). */
public final class BlogRevisionLinks {
    private BlogRevisionLinks() {}

    /** Thẻ (tag) gắn với một phiên bản bài viết (blog_revision_tags). */
    @Entity(name = "BlogRevisionTag")
    @Table(name = "blog_revision_tags",
            uniqueConstraints = @UniqueConstraint(name = "uk_blog_revision_tag", columnNames = {"revision_id", "tag_id"}),
            indexes = @Index(name = "idx_blog_revision_tags_tag", columnList = "tag_id"))
    @Getter
    @Setter
    @NoArgsConstructor
    public static class RevisionTag {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(name = "revision_id", nullable = false)
        private String revisionId;
        @Column(name = "tag_id", nullable = false)
        private String tagId;

        public RevisionTag(String revisionId, String tagId) {
            this.revisionId = revisionId;
            this.tagId = tagId;
        }
    }

    /** Event linked to one revision (blog_revision_events). No foreign key to events is needed; the event may later be cancelled or removed. */
    @Entity(name = "BlogRevisionEvent")
    @Table(name = "blog_revision_events",
            uniqueConstraints = @UniqueConstraint(name = "uk_blog_revision_event", columnNames = {"revision_id", "event_id"}),
            indexes = @Index(name = "idx_blog_revision_events_event", columnList = "event_id"))
    @Getter
    @Setter
    @NoArgsConstructor
    public static class RevisionEvent {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(name = "revision_id", nullable = false)
        private String revisionId;
        @Column(name = "event_id", nullable = false)
        private String eventId;
        @Column(name = "display_order", nullable = false)
        private int displayOrder;
        @Column(name = "created_at", updatable = false)
        private LocalDateTime createdAt;

        public RevisionEvent(String revisionId, String eventId, int displayOrder) {
            this.revisionId = revisionId;
            this.eventId = eventId;
            this.displayOrder = displayOrder;
        }

        @PrePersist
        void onCreate() {
            createdAt = LocalDateTime.now();
        }
    }
}
