package com.haloticket.event_service.blog.service;

import java.time.LocalDateTime;

/**
 * Sự kiện nghiệp vụ phát bên trong giao dịch DB:
 * <ul>
 *   <li>Hủy cache Redis (lắng nghe {@code AFTER_COMMIT}): PUBLISHED, APPROVED, UNPUBLISHED, FEATURED_CHANGED, TAXONOMY_CHANGED.</li>
 *   <li>Ghi outbox thông báo kiểm duyệt (trong cùng giao dịch): SUBMITTED (gửi Admin), APPROVED, REJECTED (kèm lý do), UNPUBLISHED (kèm lý do).</li>
 * </ul>
 */
public record BlogDomainEvent(Type type, String postId, String slug, String revisionId, String actorId, String ownerUserId,
                              String authorType, String reason, LocalDateTime at) {
    public enum Type {
        SUBMITTED, WITHDRAWN, APPROVED, REJECTED, CHANGES_REQUESTED, PUBLISHED, UNPUBLISHED, RESTORED, FEATURED_CHANGED, TAXONOMY_CHANGED, RISK_HIGH
    }
}
