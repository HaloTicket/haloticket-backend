package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ghi bản ghi outbox thông báo Blog trong CÙNG giao dịch nghiệp vụ với thay đổi trạng thái bài viết/phiên bản.
 * Bảo đảm giao dịch rollback thì không sinh outbox, còn khi commit thành công thì sự kiện chắc chắn được phát sang Kafka
 * với {@code eventId} ổn định để Notification Service chống trùng lặp.
 */
@Service
@RequiredArgsConstructor
public class BlogNotificationOutboxService {

    private static final String ADMIN_RECIPIENT = "ADMIN";

    private final BlogNotificationOutboxRepository outboxRepository;
    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /**
     * Lắng nghe đồng bộ trong giao dịch hiện hành để lưu outbox nguyên tử với cập nhật DB.
     */
    @EventListener
    public void enqueueInTransaction(BlogDomainEvent event) {
        if (event == null || event.type() == null || event.postId() == null) return;
        switch (event.type()) {
            case SUBMITTED -> enqueueSubmitted(event);
            case APPROVED -> enqueueApproved(event);
            case REJECTED -> enqueueRejected(event);
            case UNPUBLISHED -> enqueueUnpublished(event);
            default -> {
                // PUBLISHED (bài chính thức Admin), WITHDRAWN, FEATURED_CHANGED, TAXONOMY_CHANGED không gửi thông báo kiểm duyệt
            }
        }
    }

    private void enqueueSubmitted(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        String requestType = post.getPublishedRevisionId() != null ? "EDIT" : "NEW_POST";
        String eventKey = "blog:SUBMITTED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/admin/blog/moderation/" + rev.getId();

        saveOutbox(eventKey, post.getId(), "BLOG_SUBMITTED", ADMIN_RECIPIENT, post, rev, requestType, null, deepLink, null);
    }

    private void enqueueApproved(BlogDomainEvent event) {
        if (event.ownerUserId() == null || event.ownerUserId().isBlank()) return;
        if (!AuthorType.ORGANIZER.name().equals(event.authorType())) return;
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        boolean isEdit = revisions.findByPostIdOrderByVersionNumberDesc(post.getId()).stream()
                .anyMatch(r -> r.getStatus() == RevisionStatus.SUPERSEDED);
        String requestType = isEdit ? "EDIT" : "NEW_POST";
        String eventKey = "blog:APPROVED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/blog/" + post.getSlug();
        String manageDeepLink = "/organizer/my-posts";

        saveOutbox(eventKey, post.getId(), "BLOG_APPROVED", event.ownerUserId(), post, rev, requestType,
                event.reason(), deepLink, manageDeepLink);
    }

    private void enqueueRejected(BlogDomainEvent event) {
        if (event.ownerUserId() == null || event.ownerUserId().isBlank()) return;
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        String requestType = post.getPublishedRevisionId() != null ? "EDIT" : "NEW_POST";
        String eventKey = "blog:REJECTED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/organizer/my-posts";

        saveOutbox(eventKey, post.getId(), "BLOG_REJECTED", event.ownerUserId(), post, rev, requestType,
                event.reason(), deepLink, deepLink);
    }

    private void enqueueUnpublished(BlogDomainEvent event) {
        // Chỉ gửi thông báo cho BTC khi bài của BTC bị Admin gỡ khỏi công khai (hoặc khác chủ sở hữu kèm lý do)
        if (event.ownerUserId() == null || event.ownerUserId().isBlank()) return;
        if (!AuthorType.ORGANIZER.name().equals(event.authorType())) return;
        boolean adminAction = event.reason() != null && !event.reason().isBlank();
        if (!adminAction && event.ownerUserId().equals(event.actorId())) return;

        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null) return;

        long postVersion = post.getVersion() == null ? 0L : post.getVersion();
        String eventKey = "blog:UNPUBLISHED:" + post.getId() + ":" + (event.revisionId() == null ? "none" : event.revisionId())
                + ":pv" + postVersion;
        String deepLink = "/organizer/my-posts";

        saveOutbox(eventKey, post.getId(), "BLOG_UNPUBLISHED", event.ownerUserId(), post, rev, "UNPUBLISH",
                event.reason(), deepLink, deepLink);
    }

    private void saveOutbox(String eventKey, String postId, String eventType, String recipientUserId,
                            BlogPost post, BlogRevision rev, String requestType, String reason,
                            String deepLink, String manageDeepLink) {
        if (outboxRepository.existsByEventKey(eventKey)) return;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventKey);
        payload.put("eventType", eventType);
        payload.put("recipientUserId", recipientUserId);
        payload.put("postId", post.getId());
        payload.put("slug", post.getSlug());
        if (rev != null) {
            payload.put("revisionId", rev.getId());
            payload.put("versionNumber", rev.getVersionNumber());
            payload.put("postTitle", rev.getTitle());
        }
        payload.put("requestType", requestType);
        if (reason != null && !reason.isBlank()) {
            payload.put("reason", reason.trim());
        }
        payload.put("deepLink", deepLink);
        if (manageDeepLink != null && !manageDeepLink.isBlank()) {
            payload.put("manageDeepLink", manageDeepLink);
        }
        payload.put("occurredAt", Instant.now().toString());

        Instant now = Instant.now();
        outboxRepository.save(BlogNotificationOutbox.builder()
                .eventKey(eventKey)
                .postId(postId)
                .eventType(eventType)
                .payload(toJson(payload))
                .status(BlogNotificationOutbox.STATUS_PENDING)
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Không thể tuần tự hóa payload outbox thông báo Blog", e);
        }
    }
}
