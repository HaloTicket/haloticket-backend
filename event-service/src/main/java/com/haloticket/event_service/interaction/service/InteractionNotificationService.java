package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.repository.BlogRevisionEventRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import com.haloticket.event_service.interaction.document.InteractionReactionDocument;
import com.haloticket.event_service.interaction.document.InteractionReportDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentAuthorType;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import com.haloticket.event_service.interaction.repository.InteractionNotificationOutboxRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.organizer.authz.OrganizerRolePermissions;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.authz.RolePermissions;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.NotificationAdminDirectoryClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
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
    private static final int ADMIN_DIRECTORY_LIMIT = 200;

    private final InteractionNotificationOutboxRepository outboxRepository;
    private final OrganizerMemberRepository organizerMemberRepository;
    private final StaffAssignmentRepository staffAssignmentRepository;
    private final EventOrganizerRepository eventOrganizerRepository;
    private final BlogRevisionEventRepository blogRevisionEventRepository;
    private final InteractionHelper helper;
    private final ObjectProvider<NotificationAdminDirectoryClient> adminDirectoryClientProvider;

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public void notifyFollowedPost(String userId, EventOrganizer profile, BlogPost post, BlogRevision revision) {
        if (!hasText(userId) || profile == null || post == null || revision == null) return;
        String type = "FOLLOWED_POST_PUBLISHED";
        String key = type + ":" + post.getId() + ":" + userId;
        Map<String, Object> payload = basePayload(key, type, userId);
        payload.put("organizerId", profile.getId());
        payload.put("organizerName", profile.getName());
        payload.put("postId", post.getId());
        payload.put("postSlug", post.getSlug());
        payload.put("postTitle", revision.getTitle());
        enqueue(key, payload, post.getId());
    }

    public void notifySaleOpening(String userId, String eventId, String title, Instant opensAt, boolean open) {
        String type = open ? "EVENT_SALE_OPENED" : "EVENT_SALE_SOON";
        String key = type + ":" + eventId + ":" + userId + ":" + opensAt;
        var payload = basePayload(key, type, userId);
        payload.put("eventId", eventId);
        payload.put("eventTitle", title);
        payload.put("saleStartsAt", opensAt);
        enqueue(key, payload, eventId);
    }

    public void notifyFollowedSale(String userId, EventOrganizer profile, Event event, Instant saleStartsAt) {
        if (!hasText(userId) || profile == null || event == null) return;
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

    public void notifyBlogCommentCreated(BlogPost post, BlogRevision revision, CommentDocument comment) {
        if (post == null || comment == null || !hasText(comment.getId())) return;
        Set<String> recipients = blogCommentRecipients(post, comment.getAuthorId());
        if (recipients.isEmpty()) return;
        String actorName = resolveActorName(comment.getAuthorId());
        String postTitle = resolvePostTitle(post, revision);
        for (String recipient : recipients) {
            String key = "BLOG_COMMENT_CREATED:" + comment.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(key, "BLOG_COMMENT_CREATED", recipient);
            payload.put("postId", post.getId());
            payload.put("postSlug", post.getSlug());
            if (postTitle != null) payload.put("postTitle", postTitle);
            payload.put("commentId", comment.getId());
            if (hasText(comment.getAuthorId())) payload.put("actorId", comment.getAuthorId());
            if (actorName != null) payload.put("actorName", actorName);
            if (hasText(post.getOrganizerProfileId())) payload.put("organizerId", post.getOrganizerProfileId());
            enqueue(key, payload, comment.getId());
        }
    }

    public void notifyBlogCommentReplied(
            BlogPost post, BlogRevision revision, CommentDocument rootDoc, CommentDocument directParent, CommentDocument reply) {
        if (post == null || rootDoc == null || directParent == null || reply == null || !hasText(reply.getId())) return;
        Set<String> recipients = new LinkedHashSet<>();
        if (hasText(directParent.getAuthorId())) recipients.add(directParent.getAuthorId().trim());
        if (hasText(rootDoc.getAuthorId())) recipients.add(rootDoc.getAuthorId().trim());
        if (hasText(reply.getAuthorId())) recipients.remove(reply.getAuthorId().trim());
        if (recipients.isEmpty()) return;

        String actorName = resolveActorName(reply.getAuthorId());
        String postTitle = resolvePostTitle(post, revision);
        for (String recipient : recipients) {
            String key = "BLOG_COMMENT_REPLIED:" + reply.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(key, "BLOG_COMMENT_REPLIED", recipient);
            payload.put("postId", post.getId());
            payload.put("postSlug", post.getSlug());
            if (postTitle != null) payload.put("postTitle", postTitle);
            payload.put("commentId", rootDoc.getId());
            payload.put("replyId", reply.getId());
            payload.put("parentCommentId", directParent.getId());
            if (hasText(reply.getAuthorId())) payload.put("actorId", reply.getAuthorId());
            if (actorName != null) payload.put("actorName", actorName);
            enqueue(key, payload, reply.getId());
        }
    }

    public void notifyBlogCommentLiked(
            BlogPost post, BlogRevision revision, CommentDocument comment, InteractionReactionDocument reaction, String actorId) {
        if (post == null || comment == null || reaction == null || !hasText(comment.getAuthorId())) return;
        if (comment.getAuthorType() == CommentAuthorType.ORGANIZER) return;
        if (comment.getAuthorId().equals(actorId)) return;

        String key = "BLOG_COMMENT_LIKED:" + comment.getId() + ":" + actorId + ":" + reaction.getId();
        Map<String, Object> payload = basePayload(key, "BLOG_COMMENT_LIKED", comment.getAuthorId());
        payload.put("postId", post.getId());
        payload.put("postSlug", post.getSlug());
        String postTitle = resolvePostTitle(post, revision);
        if (postTitle != null) payload.put("postTitle", postTitle);
        payload.put("commentId", comment.getId());
        if (hasText(comment.getParentId())) {
            payload.put("parentCommentId", comment.getParentId());
        }
        payload.put("actorId", actorId);
        String actorName = resolveActorName(actorId);
        if (actorName != null) payload.put("actorName", actorName);
        enqueue(key, payload, comment.getId());
    }

    public void notifyReviewCreated(Event event, ReviewDocument review) {
        if (review == null || !hasText(review.getId())) return;
        String orgId = hasText(review.getOrganizerId())
                ? review.getOrganizerId()
                : OrganizerAccessService.resolvePrimaryOrganizerId(event);
        Set<String> recipients = organizerRecipients(
                event, orgId, Permission.REVIEW_REPLY, OrganizerPermission.REVIEW_REPLY, review.getUserId());
        if (recipients.isEmpty()) return;

        String eventTitle = resolveEventTitle(event);
        String organizerName = resolveOrganizerName(orgId);
        String actorName = resolveActorName(review.getUserId());
        for (String recipient : recipients) {
            String eventKey = "REVIEW_CREATED:" + review.getId() + ":v" + review.getVersion() + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, "REVIEW_CREATED", recipient);
            payload.put("eventId", review.getEventId());
            payload.put("eventTitle", eventTitle);
            payload.put("reviewId", review.getId());
            if (hasText(orgId)) payload.put("organizerId", orgId);
            if (organizerName != null) payload.put("organizerName", organizerName);
            payload.put("rating", review.getRating());
            if (hasText(review.getUserId())) payload.put("actorId", review.getUserId());
            if (actorName != null) payload.put("actorName", actorName);
            enqueue(eventKey, payload, review.getId());
        }
    }

    public void notifyReviewReplied(Event event, ReviewDocument review, ReviewReplyDocument reply, String actorUserId) {
        if (review == null || reply == null || !hasText(review.getUserId())) return;
        if (review.getUserId().equals(actorUserId)) return;
        String eventTitle = resolveEventTitle(event);
        String orgId = hasText(reply.getOrganizerId()) ? reply.getOrganizerId() : review.getOrganizerId();
        String organizerName = resolveOrganizerName(orgId);
        String actorName = resolveActorName(actorUserId);
        String eventKey = "REVIEW_REPLIED:" + reply.getId() + ":v" + reply.getVersion();
        Map<String, Object> payload = basePayload(eventKey, "REVIEW_REPLIED", review.getUserId());
        payload.put("eventId", review.getEventId());
        payload.put("eventTitle", eventTitle);
        payload.put("reviewId", review.getId());
        payload.put("replyId", reply.getId());
        if (hasText(orgId)) payload.put("organizerId", orgId);
        if (organizerName != null) payload.put("organizerName", organizerName);
        if (hasText(actorUserId)) payload.put("actorId", actorUserId);
        if (actorName != null) payload.put("actorName", actorName);
        enqueue(eventKey, payload, review.getId());
    }

    public void notifyReviewHelpful(
            Event event, ReviewDocument review, InteractionReactionDocument reaction, String actorId) {
        if (review == null || reaction == null || !hasText(review.getUserId())) return;
        if (review.getUserId().equals(actorId)) return;
        String eventKey = "REVIEW_HELPFUL:" + review.getId() + ":" + actorId + ":" + reaction.getId();
        Map<String, Object> payload = basePayload(eventKey, "REVIEW_HELPFUL", review.getUserId());
        payload.put("eventId", review.getEventId());
        payload.put("eventTitle", resolveEventTitle(event));
        payload.put("reviewId", review.getId());
        payload.put("actorId", actorId);
        String actorName = resolveActorName(actorId);
        if (actorName != null) payload.put("actorName", actorName);
        enqueue(eventKey, payload, review.getId());
    }

    public void notifyReviewVisibilityChanged(
            Event event, ReviewDocument review, boolean hidden, String moderationLogId, String reason, String adminId) {
        if (review == null || !hasText(review.getUserId())) return;
        if (review.getUserId().equals(adminId)) return;
        String eventType = hidden ? "REVIEW_HIDDEN" : "REVIEW_RESTORED";
        String eventKey = eventType + ":" + review.getId() + ":" + moderationLogId;
        Map<String, Object> payload = basePayload(eventKey, eventType, review.getUserId());
        payload.put("eventId", review.getEventId());
        payload.put("eventTitle", resolveEventTitle(event));
        payload.put("reviewId", review.getId());
        if (hasText(reason)) payload.put("reason", reason.trim());
        if (hasText(adminId)) payload.put("actorId", adminId);
        enqueue(eventKey, payload, review.getId());
    }

    public void notifyReviewReplyVisibilityChanged(
            Event event, ReviewDocument review, ReviewReplyDocument reply,
            boolean hidden, String moderationLogId, String reason, String adminId) {
        if (reply == null || review == null || !hasText(reply.getId())) return;
        String orgId = hasText(reply.getOrganizerId())
                ? reply.getOrganizerId()
                : (hasText(review.getOrganizerId()) ? review.getOrganizerId() : OrganizerAccessService.resolvePrimaryOrganizerId(event));
        Set<String> recipients = organizerRecipients(
                event, orgId, Permission.REVIEW_REPLY, OrganizerPermission.REVIEW_REPLY, adminId);
        if (recipients.isEmpty()) return;

        String eventType = hidden ? "REVIEW_REPLY_HIDDEN" : "REVIEW_REPLY_RESTORED";
        String eventTitle = resolveEventTitle(event);
        for (String recipient : recipients) {
            String eventKey = eventType + ":" + reply.getId() + ":" + moderationLogId + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, eventType, recipient);
            payload.put("eventId", review.getEventId());
            payload.put("eventTitle", eventTitle);
            payload.put("reviewId", review.getId());
            payload.put("replyId", reply.getId());
            if (hasText(orgId)) payload.put("organizerId", orgId);
            if (hasText(reason)) payload.put("reason", reason.trim());
            if (hasText(adminId)) payload.put("actorId", adminId);
            enqueue(eventKey, payload, reply.getId());
        }
    }

    public void notifyEventQuestionCreated(Event event, CommentDocument question) {
        if (event == null || question == null || !hasText(question.getId())) return;
        String organizerId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        Set<String> recipients = organizerRecipients(
                event, organizerId, Permission.QUESTION_REPLY, OrganizerPermission.QUESTION_REPLY, question.getAuthorId());
        if (recipients.isEmpty()) return;

        String actorName = resolveActorName(question.getAuthorId());
        String eventTitle = resolveEventTitle(event);
        for (String recipient : recipients) {
            String eventKey = "EVENT_QUESTION_CREATED:" + question.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, "EVENT_QUESTION_CREATED", recipient);
            payload.put("eventId", event.getId());
            payload.put("eventTitle", eventTitle);
            payload.put("commentId", question.getId());
            if (hasText(organizerId)) payload.put("organizerId", organizerId);
            if (hasText(question.getAuthorId())) payload.put("actorId", question.getAuthorId());
            if (actorName != null) payload.put("actorName", actorName);
            enqueue(eventKey, payload, question.getId());
        }
    }

    public void notifyEventQuestionCustomerReplied(
            Event event, CommentDocument rootQuestion, CommentDocument directParent, CommentDocument reply) {
        if (rootQuestion == null || directParent == null || reply == null || !hasText(reply.getId())) return;
        String organizerId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        Set<String> recipients = new LinkedHashSet<>();
        addQuestionReplyParticipantRecipients(recipients, event, organizerId, directParent, reply.getAuthorId());
        addQuestionReplyParticipantRecipients(recipients, event, organizerId, rootQuestion, reply.getAuthorId());
        if (hasText(reply.getAuthorId())) {
            recipients.remove(reply.getAuthorId().trim());
        }
        if (recipients.isEmpty()) return;

        String eventTitle = resolveEventTitle(event);
        String actorName = resolveActorName(reply.getAuthorId());
        for (String recipient : recipients) {
            String eventKey = "EVENT_QUESTION_REPLIED:" + reply.getId() + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, "EVENT_QUESTION_REPLIED", recipient);
            payload.put("eventId", event != null ? event.getId() : reply.getTargetId());
            payload.put("eventTitle", eventTitle);
            payload.put("commentId", rootQuestion.getId());
            payload.put("replyId", reply.getId());
            payload.put("parentCommentId", directParent.getId());
            payload.put("official", "false");
            if (hasText(reply.getAuthorId())) payload.put("actorId", reply.getAuthorId());
            if (actorName != null) payload.put("actorName", actorName);
            enqueue(eventKey, payload, reply.getId());
        }
    }

    public void notifyEventQuestionOrganizerReplied(Event event, CommentDocument rootQuestion, CommentDocument reply) {
        if (rootQuestion == null || reply == null || !hasText(rootQuestion.getAuthorId())) return;
        if (rootQuestion.getAuthorId().equals(reply.getAuthorId())) return;
        String eventKey = "EVENT_QUESTION_REPLIED:" + reply.getId();
        Map<String, Object> payload = basePayload(eventKey, "EVENT_QUESTION_REPLIED", rootQuestion.getAuthorId());
        payload.put("eventId", event != null ? event.getId() : reply.getTargetId());
        payload.put("eventTitle", resolveEventTitle(event));
        payload.put("commentId", rootQuestion.getId());
        payload.put("replyId", reply.getId());
        payload.put("parentCommentId", rootQuestion.getId());
        payload.put("official", "true");
        if (hasText(reply.getOrganizerId())) {
            payload.put("organizerId", reply.getOrganizerId());
            String orgName = resolveOrganizerName(reply.getOrganizerId());
            if (orgName != null) payload.put("organizerName", orgName);
        }
        if (hasText(reply.getAuthorId())) payload.put("actorId", reply.getAuthorId());
        String actorName = resolveActorName(reply.getAuthorId());
        if (actorName != null) payload.put("actorName", actorName);
        enqueue(eventKey, payload, reply.getId());
    }

    public void notifyCommentVisibilityChanged(
            CommentDocument comment, Event event, BlogPost post, BlogRevision revision,
            boolean hidden, String moderationLogId, String reason, String adminId) {
        if (comment == null || !hasText(comment.getId())) return;

        Set<String> recipients = new LinkedHashSet<>();
        String orgId = null;
        if (comment.getAuthorType() == CommentAuthorType.ORGANIZER) {
            if (comment.getTargetType() == CommentTargetType.EVENT) {
                orgId = hasText(comment.getOrganizerId())
                        ? comment.getOrganizerId()
                        : OrganizerAccessService.resolvePrimaryOrganizerId(event);
                recipients.addAll(organizerRecipients(
                        event, orgId, Permission.QUESTION_REPLY, OrganizerPermission.QUESTION_REPLY, adminId));
            } else if (post != null) {
                orgId = post.getOrganizerProfileId();
                recipients.addAll(blogCommentRecipients(post, adminId));
            }
        } else if (hasText(comment.getAuthorId()) && !comment.getAuthorId().equals(adminId)) {
            recipients.add(comment.getAuthorId().trim());
        }
        if (recipients.isEmpty()) return;

        String eventType = hidden ? "COMMENT_HIDDEN" : "COMMENT_RESTORED";
        String postTitle = resolvePostTitle(post, revision);
        for (String recipient : recipients) {
            String eventKey = eventType + ":" + comment.getId() + ":" + moderationLogId + ":" + recipient;
            Map<String, Object> payload = basePayload(eventKey, eventType, recipient);
            payload.put("targetType", comment.getTargetType().name());
            if (comment.getAuthorType() != null) payload.put("authorType", comment.getAuthorType().name());
            payload.put("commentId", comment.getId());
            if (hasText(comment.getParentId())) payload.put("parentCommentId", comment.getParentId());
            if (comment.getTargetType() == CommentTargetType.BLOG_POST && post != null) {
                payload.put("postId", post.getId());
                payload.put("postSlug", post.getSlug());
                if (postTitle != null) payload.put("postTitle", postTitle);
            } else if (comment.getTargetType() == CommentTargetType.EVENT) {
                payload.put("eventId", event != null ? event.getId() : comment.getTargetId());
                payload.put("eventTitle", resolveEventTitle(event));
                String resolvedOrgId = orgId != null ? orgId : OrganizerAccessService.resolvePrimaryOrganizerId(event);
                if (hasText(resolvedOrgId)) payload.put("organizerId", resolvedOrgId);
            }
            if (hasText(reason)) payload.put("reason", reason.trim());
            if (hasText(adminId)) payload.put("actorId", adminId);
            enqueue(eventKey, payload, comment.getId());
        }
    }

    public void notifyReportCreated(
            InteractionReportDocument report, Event event, BlogPost post, ReviewDocument review, CommentDocument comment) {
        if (report == null || !hasText(report.getId())) return;
        List<String> resolvedAdmins = resolveActiveAdminIds(report.getReporterId());
        if (resolvedAdmins == null) {
            if (!EventAccessService.isPlatformAdmin()) {
                String eventKey = "INTERACTION_REPORT_CREATED:" + report.getId();
                enqueueReportCreated(eventKey, ADMIN_RECIPIENT, report, event, post, review, comment);
            }
            return;
        }
        for (String adminId : resolvedAdmins) {
            String eventKey = "INTERACTION_REPORT_CREATED:" + report.getId() + ":" + adminId;
            enqueueReportCreated(eventKey, adminId, report, event, post, review, comment);
        }
    }

    private void enqueueReportCreated(
            String eventKey, String recipientUserId,
            InteractionReportDocument report, Event event, BlogPost post, ReviewDocument review, CommentDocument comment) {
        Map<String, Object> payload = basePayload(eventKey, "INTERACTION_REPORT_CREATED", recipientUserId);
        payload.put("reportId", report.getId());
        payload.put("targetType", report.getTargetType().name());
        payload.put("targetId", report.getTargetId());
        payload.put("reason", report.getReason().name());
        if (hasText(report.getReporterId())) payload.put("actorId", report.getReporterId());

        if (event != null && !Boolean.TRUE.equals(event.getIsPrivate())) {
            payload.put("eventId", event.getId());
        }
        if (review != null && hasText(review.getId())) {
            payload.put("reviewId", review.getId());
        }
        if (comment != null && hasText(comment.getId())) {
            payload.put("commentId", comment.getId());
        }
        if (post != null) {
            payload.put("postId", post.getId());
            payload.put("postSlug", post.getSlug());
        }
        enqueue(eventKey, payload, report.getId());
    }

    /** Trả về {@code null} nếu thư mục quản trị viên rỗng hoặc không khả dụng; ngược lại trả danh sách đã loại trừ người thực hiện. */
    private List<String> resolveActiveAdminIds(String excludeActorId) {
        NotificationAdminDirectoryClient client = adminDirectoryClientProvider != null
                ? adminDirectoryClientProvider.getIfAvailable()
                : null;
        if (client == null) {
            return null;
        }
        List<String> raw;
        try {
            raw = client.activeAdminIds(ADMIN_DIRECTORY_LIMIT);
        } catch (Exception ex) {
            log.debug("Không thể truy vấn danh sách admin từ user-service: {}", ex.getMessage());
            return null;
        }
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Set<String> admins = new LinkedHashSet<>();
        for (String id : raw) {
            if (hasText(id)) {
                admins.add(id.trim());
            }
        }
        if (admins.isEmpty()) {
            return null;
        }
        if (hasText(excludeActorId)) {
            admins.remove(excludeActorId.trim());
        }
        return List.copyOf(admins);
    }

    public void notifyReportResolved(
            List<InteractionReportDocument> resolvedReports, String action, String note, String adminId,
            Event event, BlogPost post, ReviewDocument review, CommentDocument comment) {
        if (resolvedReports == null || resolvedReports.isEmpty()) return;
        Set<String> seenReporters = new LinkedHashSet<>();
        for (InteractionReportDocument rep : resolvedReports) {
            if (!hasText(rep.getReporterId())) continue;
            if (rep.getReporterId().equals(adminId)) continue;
            if (!seenReporters.add(rep.getReporterId())) continue;

            String eventKey = "REPORT_RESOLVED:" + rep.getId();
            Map<String, Object> payload = basePayload(eventKey, "REPORT_RESOLVED", rep.getReporterId());
            payload.put("reportId", rep.getId());
            payload.put("targetType", rep.getTargetType().name());
            payload.put("targetId", rep.getTargetId());
            payload.put("action", action);
            if (hasText(note)) payload.put("note", note.trim());
            if (hasText(adminId)) payload.put("actorId", adminId);

            if (event != null && !Boolean.TRUE.equals(event.getIsPrivate())) {
                payload.put("eventId", event.getId());
                if (hasText(event.getTitle())) payload.put("eventTitle", event.getTitle());
            } else if (rep.getTargetType() == ReportTargetType.REVIEW && review != null && event == null) {
                payload.put("eventId", review.getEventId());
            }
            if (review != null && hasText(review.getId())) {
                payload.put("reviewId", review.getId());
            }
            if (comment != null && hasText(comment.getId())) {
                payload.put("commentId", comment.getId());
            }
            if (post != null) {
                payload.put("postId", post.getId());
                payload.put("postSlug", post.getSlug());
            }
            enqueue(eventKey, payload, rep.getId());
        }
    }

    public boolean notifyReviewEligibleReminder(Event event, EventOrganizer organizer, String userId) {
        if (event == null || !hasText(event.getId()) || !hasText(userId)) return false;
        String eventKey = "REVIEW_ELIGIBLE_REMINDER:" + event.getId() + ":" + userId;
        Map<String, Object> payload = basePayload(eventKey, "REVIEW_ELIGIBLE_REMINDER", userId);
        payload.put("eventId", event.getId());
        payload.put("eventTitle", resolveEventTitle(event));
        String orgId = organizer != null ? organizer.getId() : OrganizerAccessService.resolvePrimaryOrganizerId(event);
        if (hasText(orgId)) {
            payload.put("organizerId", orgId);
            String orgName = organizer != null ? organizer.getName() : resolveOrganizerName(orgId);
            if (hasText(orgName)) payload.put("organizerName", orgName);
        }
        return enqueue(eventKey, payload, event.getId());
    }

    /**
     * Phân giải danh sách người nhận phía Ban tổ chức theo đúng quyền trên Ban tổ chức và phân công sự kiện:
     * 1) Thành viên ACTIVE của {@code primaryOrganizerId} (khi hồ sơ BTC chưa bị REVOKED) có quyền {@code orgPermission};
     * 2) Nhân sự ACTIVE trên sự kiện có quyền {@code eventPermission};
     * 3) Dự phòng {@code event.createdBy} CHỈ KHI người này không có bản ghi bị thu hồi/hạn chế trên BTC hoặc sự kiện.
     */
    Set<String> organizerRecipients(
            Event event, String organizerId, Permission eventPermission, OrganizerPermission orgPermission, String excludeUserId) {
        Set<String> ids = new LinkedHashSet<>();
        Set<String> blockedFromFallback = new HashSet<>();

        String primaryOrgId = hasText(organizerId)
                ? organizerId.trim()
                : OrganizerAccessService.resolvePrimaryOrganizerId(event);

        if (hasText(primaryOrgId)) {
            EventOrganizer org = eventOrganizerRepository.findById(primaryOrgId).orElse(null);
            boolean orgActive = org != null && org.getStatus() != EventOrganizerStatus.REVOKED;
            for (OrganizerMember member : organizerMemberRepository.findByOrganizerIdOrderByCreatedAtAsc(primaryOrgId)) {
                if (!hasText(member.getUserId())) continue;
                String uid = member.getUserId().trim();
                if (orgActive && member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE) {
                    if (OrganizerRolePermissions.of(member.getRole()).contains(orgPermission)) {
                        ids.add(uid);
                    } else {
                        blockedFromFallback.add(uid);
                    }
                } else {
                    blockedFromFallback.add(uid);
                }
            }
            if (!orgActive && org != null && hasText(org.getUserId())) {
                blockedFromFallback.add(org.getUserId().trim());
            }
        }

        if (event != null && hasText(event.getId())) {
            for (StaffAssignment sa : staffAssignmentRepository.findByEventId(event.getId())) {
                if (!hasText(sa.getUserId())) continue;
                String uid = sa.getUserId().trim();
                if (sa.getStatus() == StaffAssignmentStatus.ACTIVE) {
                    if (RolePermissions.of(sa.getRole()).contains(eventPermission)) {
                        ids.add(uid);
                    } else {
                        blockedFromFallback.add(uid);
                    }
                } else {
                    blockedFromFallback.add(uid);
                }
            }
        }

        if (event != null && hasText(event.getCreatedBy())) {
            String creator = event.getCreatedBy().trim();
            if (!blockedFromFallback.contains(creator)) {
                ids.add(creator);
            }
        }

        if (hasText(excludeUserId)) {
            ids.remove(excludeUserId.trim());
        }
        return ids;
    }

    private Set<String> blogCommentRecipients(BlogPost post, String excludeUserId) {
        Set<String> recipients = new LinkedHashSet<>();
        if (hasText(post.getOrganizerId())) recipients.add(post.getOrganizerId().trim());
        if (hasText(post.getAuthorId())) recipients.add(post.getAuthorId().trim());

        if (hasText(post.getOrganizerProfileId())) {
            EventOrganizer org = eventOrganizerRepository.findById(post.getOrganizerProfileId()).orElse(null);
            if (org != null && org.getStatus() != EventOrganizerStatus.REVOKED) {
                for (OrganizerMember member : organizerMemberRepository.findByOrganizerIdOrderByCreatedAtAsc(org.getId())) {
                    if (member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE
                            && hasText(member.getUserId())
                            && (member.getRole() == OrganizerMemberRole.OWNER
                            || member.getRole() == OrganizerMemberRole.ADMIN
                            || member.getRole() == OrganizerMemberRole.MANAGER)) {
                        recipients.add(member.getUserId().trim());
                    }
                }
            }
        }

        String revId = hasText(post.getPublishedRevisionId()) ? post.getPublishedRevisionId() : post.getLatestRevisionId();
        if (hasText(revId)) {
            List<RevisionEvent> linkedEvents = blogRevisionEventRepository.findByRevisionIdInOrderByDisplayOrderAsc(List.of(revId));
            for (RevisionEvent re : linkedEvents) {
                if (!hasText(re.getEventId())) continue;
                for (StaffAssignment sa : staffAssignmentRepository.findByEventId(re.getEventId())) {
                    if (sa.getStatus() == StaffAssignmentStatus.ACTIVE
                            && hasText(sa.getUserId())
                            && RolePermissions.of(sa.getRole()).contains(Permission.BLOG_MANAGE)) {
                        recipients.add(sa.getUserId().trim());
                    }
                }
            }
        }

        if (hasText(excludeUserId)) {
            recipients.remove(excludeUserId.trim());
        }
        return recipients;
    }

    private void addQuestionReplyParticipantRecipients(
            Set<String> recipients, Event event, String organizerId, CommentDocument comment, String excludeUserId) {
        if (comment == null) return;
        if (comment.getAuthorType() == CommentAuthorType.ORGANIZER) {
            recipients.addAll(organizerRecipients(
                    event, organizerId, Permission.QUESTION_REPLY, OrganizerPermission.QUESTION_REPLY, excludeUserId));
        } else if (hasText(comment.getAuthorId())) {
            recipients.add(comment.getAuthorId().trim());
        }
    }

    private String resolveActorName(String userId) {
        if (!hasText(userId)) return null;
        InternalUserResponse user = helper.usersById(List.of(userId)).get(userId);
        return InteractionHelper.displayUserName(user, null);
    }

    private String resolveOrganizerName(String organizerId) {
        if (!hasText(organizerId)) return null;
        EventOrganizer org = eventOrganizerRepository.findById(organizerId).orElse(null);
        return org != null && hasText(org.getName()) ? org.getName() : null;
    }

    private static String resolveEventTitle(Event event) {
        return event != null && hasText(event.getTitle()) ? event.getTitle() : "Sự kiện";
    }

    private static String resolvePostTitle(BlogPost post, BlogRevision revision) {
        if (revision != null && hasText(revision.getTitle())) return revision.getTitle();
        return post != null ? post.getSlug() : null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, Object> basePayload(String eventKey, String eventType, String recipientUserId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notificationEventId", eventKey);
        payload.put("eventType", eventType);
        payload.put("recipientUserId", recipientUserId);
        payload.put("occurredAt", Instant.now().toString());
        return payload;
    }

    private boolean enqueue(String eventKey, Map<String, Object> payload, String aggregateId) {
        if (outboxRepository.existsByEventKey(eventKey)) {
            return false;
        }
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Không thể tuần tự hóa thông báo Interaction " + eventKey, ex);
        }
        try {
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
            return true;
        } catch (DuplicateKeyException ignored) {
            // Idempotent
            return false;
        }
    }
}
