package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import com.haloticket.event_service.interaction.document.InteractionReportDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.repository.InteractionNotificationOutboxRepository;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/** Tạo sự kiện thông báo bất đồng bộ trong {@code interaction_notification_outbox} để phát sang Kafka. */
@Service
@RequiredArgsConstructor
@Slf4j
public class InteractionNotificationService {

    private static final String ADMIN_RECIPIENT = "ADMIN";

    private final InteractionNotificationOutboxRepository outboxRepository;
    private final OrganizerMemberRepository organizerMemberRepository;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public void notifyFollowedPost(String userId, EventOrganizer profile, BlogPost post, BlogRevision revision) {
        String type = "FOLLOWED_POST_PUBLISHED";
        String key = type + ":" + post.getId() + ":" + userId;
        Map<String, Object> payload = basePayload(key, type, userId);
        payload.put("organizerId", profile.getId());
        payload.put("organizerName", profile.getName());
        payload.put("postSlug", post.getSlug());
        payload.put("postTitle", revision.getTitle());
        enqueue(key, payload, post.getId());
    }

    public void notifyFollowedSale(String userId, EventOrganizer profile, Event event, Instant saleStartsAt) {
        String type = "FOLLOWED_EVENT_SALE_UPCOMING";
        String key = type + ":" + event.getId() + ":" + userId;
        Map<String, Object> payload = basePayload(key, type, userId);
        payload.put("organizerId", profile.getId());
        payload.put("organizerName", profile.getName());
        payload.put("eventId", event.getId());
        payload.put("eventTitle", event.getTitle());
        payload.put("saleStartsAt", saleStartsAt);
        enqueue(key, payload, event.getId());
    }

    public void notifyReviewCreated(Event event, ReviewDocument review) {
        if (review == null || review.getId() == null) return;
        Set<String> recipients = organizerRecipients(event, review.getOrganizerId(), review.getUserId());
        String eventTitle = event != null && event.getTitle() != null ? event.getTitle() : "Sự kiện";
        for (String recipient : recipients) {
            String eventKey = "REVIEW_CREATED:" + review.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, "REVIEW_CREATED", recipient);
            payload.put("eventId", review.getEventId());
            payload.put("eventTitle", eventTitle);
            payload.put("reviewId", review.getId());
            payload.put("organizerId", review.getOrganizerId());
            payload.put("rating", review.getRating());
            enqueue(eventKey, payload, review.getId());
        }
    }

    public void notifyReviewReplied(Event event, ReviewDocument review, ReviewReplyDocument reply, String actorUserId) {
        if (review == null || reply == null || review.getUserId() == null || review.getUserId().isBlank()) return;
        if (review.getUserId().equals(actorUserId)) return;
        String eventTitle = event != null && event.getTitle() != null ? event.getTitle() : "Sự kiện";
        String eventKey = "REVIEW_REPLIED:" + reply.getId() + ":v" + reply.getVersion();
        Map<String, Object> payload = basePayload(eventKey, "REVIEW_REPLIED", review.getUserId());
        payload.put("eventId", review.getEventId());
        payload.put("eventTitle", eventTitle);
        payload.put("reviewId", review.getId());
        payload.put("replyId", reply.getId());
        enqueue(eventKey, payload, review.getId());
    }

    public void notifyEventQuestionCreated(Event event, CommentDocument question) {
        if (event == null || question == null || question.getId() == null) return;
        String organizerId = com.haloticket.event_service.organizer.authz.OrganizerAccessService.resolvePrimaryOrganizerId(event);
        Set<String> recipients = organizerRecipients(event, organizerId, question.getAuthorId());
        for (String recipient : recipients) {
            String eventKey = "EVENT_QUESTION_CREATED:" + question.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, "EVENT_QUESTION_CREATED", recipient);
            payload.put("eventId", event.getId());
            payload.put("eventTitle", event.getTitle());
            payload.put("commentId", question.getId());
            enqueue(eventKey, payload, question.getId());
        }
    }

    public void notifyEventQuestionReplied(Event event, CommentDocument rootQuestion, CommentDocument reply) {
        if (rootQuestion == null || reply == null || rootQuestion.getAuthorId() == null) return;
        if (rootQuestion.getAuthorId().equals(reply.getAuthorId())) return;
        String eventKey = "EVENT_QUESTION_REPLIED:" + reply.getId();
        Map<String, Object> payload = basePayload(eventKey, "EVENT_QUESTION_REPLIED", rootQuestion.getAuthorId());
        payload.put("eventId", event != null ? event.getId() : reply.getTargetId());
        payload.put("eventTitle", event != null && event.getTitle() != null ? event.getTitle() : "Sự kiện");
        payload.put("commentId", rootQuestion.getId());
        payload.put("replyId", reply.getId());
        enqueue(eventKey, payload, reply.getId());
    }

    public void notifyReportCreated(InteractionReportDocument report) {
        if (report == null || report.getId() == null) return;
        String eventKey = "INTERACTION_REPORT_CREATED:" + report.getId();
        Map<String, Object> payload = basePayload(eventKey, "INTERACTION_REPORT_CREATED", ADMIN_RECIPIENT);
        payload.put("reportId", report.getId());
        payload.put("targetType", report.getTargetType().name());
        payload.put("targetId", report.getTargetId());
        payload.put("reason", report.getReason().name());
        enqueue(eventKey, payload, report.getId());
    }

    public void notifyReviewHidden(Event event, ReviewDocument review, String reason) {
        if (review == null || review.getUserId() == null || review.getUserId().isBlank()) return;
        String eventKey = "REVIEW_HIDDEN:" + review.getId() + ":v" + review.getVersion() + ":" + Instant.now().toEpochMilli();
        Map<String, Object> payload = basePayload(eventKey, "REVIEW_HIDDEN", review.getUserId());
        payload.put("eventId", review.getEventId());
        payload.put("eventTitle", event != null && event.getTitle() != null ? event.getTitle() : "Sự kiện");
        payload.put("reviewId", review.getId());
        if (reason != null) payload.put("reason", reason);
        enqueue(eventKey, payload, review.getId());
    }

    public void notifyReportResolved(List<InteractionReportDocument> resolvedReports, String action, String note) {
        if (resolvedReports == null || resolvedReports.isEmpty()) return;
        Set<String> seenReporters = new LinkedHashSet<>();
        for (InteractionReportDocument rep : resolvedReports) {
            if (rep.getReporterId() == null || rep.getReporterId().isBlank()) continue;
            if (!seenReporters.add(rep.getReporterId())) continue;
            String eventKey = "REPORT_RESOLVED:" + rep.getId();
            Map<String, Object> payload = basePayload(eventKey, "REPORT_RESOLVED", rep.getReporterId());
            payload.put("reportId", rep.getId());
            payload.put("targetType", rep.getTargetType().name());
            payload.put("targetId", rep.getTargetId());
            payload.put("action", action);
            if (note != null) payload.put("note", note);
            enqueue(eventKey, payload, rep.getId());
        }
    }

    private Set<String> organizerRecipients(Event event, String organizerId, String excludeUserId) {
        Set<String> ids = new LinkedHashSet<>();
        if (event != null && event.getCreatedBy() != null && !event.getCreatedBy().isBlank()) {
            ids.add(event.getCreatedBy().trim());
        }
        if (organizerId != null && !organizerId.isBlank()) {
            try {
                for (OrganizerMember member : organizerMemberRepository.findByOrganizerIdOrderByCreatedAtAsc(organizerId)) {
                    if (member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE
                            && member.getUserId() != null && !member.getUserId().isBlank()) {
                        ids.add(member.getUserId().trim());
                    }
                }
            } catch (Exception ignored) {
                // Giữ danh sách người nhận từ event.createdBy
            }
        }
        if (excludeUserId != null) {
            ids.remove(excludeUserId);
        }
        return ids;
    }

    private static Map<String, Object> basePayload(String eventKey, String eventType, String recipientUserId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notificationEventId", eventKey);
        payload.put("eventType", eventType);
        payload.put("recipientUserId", recipientUserId);
        return payload;
    }

    private void enqueue(String eventKey, Map<String, Object> payload, String aggregateId) {
        if (outboxRepository.existsByEventKey(eventKey)) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(payload);
            Instant now = Instant.now();
            outboxRepository.save(InteractionNotificationOutboxDocument.builder()
                    .eventKey(eventKey)
                    .eventType(String.valueOf(payload.get("eventType")))
                    .recipientUserId(String.valueOf(payload.get("recipientUserId")))
                    .aggregateId(aggregateId)
                    .payload(json)
                    .status(InteractionNotificationOutboxDocument.STATUS_PENDING)
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (DuplicateKeyException ignored) {
            // Idempotent
        } catch (JsonProcessingException ex) {
            log.warn("Không thể tuần tự hóa thông báo Interaction {}", eventKey, ex);
        } catch (Exception ex) {
            log.warn("Lưu outbox thông báo Interaction thất bại cho {}", eventKey, ex);
        }
    }
}
