package com.haloticket.event_service.blog.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Bản ghi hộp thư đi (transactional outbox) cho thông báo kiểm duyệt Blog gửi sang Kafka.
 * Được ghi trong cùng giao dịch nghiệp vụ để bảo đảm không gửi thông báo khi giao dịch rollback và không mất sự kiện khi Kafka tạm lỗi.
 */
@Entity
@Table(name = "blog_notification_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_blog_notif_outbox_event_key", columnNames = "event_key"),
        indexes = @Index(name = "idx_blog_notif_outbox_due", columnList = "status,next_attempt_at,created_at"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BlogNotificationOutbox {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PUBLISHED = "PUBLISHED";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    /** Khóa sự kiện ổn định dùng làm {@code eventId} chống trùng lặp tại Notification Service. */
    @Column(name = "event_key", nullable = false, length = 180, updatable = false)
    private String eventKey;

    @Column(name = "post_id", nullable = false, length = 255)
    private String postId;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(name = "delivery_channel", length = 32)
    private String deliveryChannel;

    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "published_at")
    private Instant publishedAt;
}
