package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionEventRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerFollow;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.authz.RolePermissions;
import com.haloticket.event_service.shared.client.NotificationAdminDirectoryClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Ghi bản ghi outbox thông báo Blog trong CÙNG giao dịch nghiệp vụ với thay đổi trạng thái bài viết/phiên bản.
 * Bảo đảm giao dịch rollback thì không sinh outbox, còn khi commit thành công thì sự kiện chắc chắn được phát sang Kafka
 * với {@code eventId} ổn định để Notification Service chống trùng lặp.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BlogNotificationOutboxService {

    private static final String ADMIN_RECIPIENT = "ADMIN";
    private static final int ADMIN_DIRECTORY_LIMIT = 200;
    private static final int MAX_PUBLISHED_AUDIENCE = 500;

    private final BlogNotificationOutboxRepository outboxRepository;
    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final BlogRevisionEventRepository revisionEvents;
    private final EventRepository eventRepository;
    private final EventOrganizerRepository eventOrganizerRepository;
    private final OrganizerMemberRepository organizerMemberRepository;
    private final StaffAssignmentRepository staffAssignmentRepository;
    private final ObjectProvider<MongoTemplate> mongoTemplateProvider;
    private final ObjectProvider<NotificationAdminDirectoryClient> adminDirectoryClientProvider;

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
            case CHANGES_REQUESTED -> enqueueChangesRequested(event);
            case UNPUBLISHED -> enqueueUnpublished(event);
            case RESTORED -> enqueueRestored(event);
            case PUBLISHED -> enqueuePublished(event);
            case RISK_HIGH -> enqueueHighRisk(event);
            default -> {
                // WITHDRAWN, FEATURED_CHANGED, TAXONOMY_CHANGED không gửi thông báo
            }
        }
    }

    private void enqueueHighRisk(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision revision = revisions.findById(event.revisionId()).orElse(null);
        if (post == null || revision == null || !post.getId().equals(revision.getPostId())) return;
        saveOutbox("blog:RISK_HIGH:" + revision.getId(), post.getId(), "BLOG_RISK_HIGH", ADMIN_RECIPIENT, post, revision,
                null, null, "/admin/blog/moderation/" + revision.getId(), null, null, null);
    }

    private void enqueueSubmitted(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        String requestType = post.getPublishedRevisionId() != null ? "EDIT" : "NEW_POST";
        String baseKey = "blog:SUBMITTED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/admin/blog/moderation/" + rev.getId();

        List<String> resolvedAdmins = resolveActiveAdminIds(event.actorId());
        if (resolvedAdmins == null) {
            if (!EventAccessService.isPlatformAdmin()) {
                saveOutbox(baseKey, post.getId(), "BLOG_SUBMITTED", ADMIN_RECIPIENT, post, rev, requestType, null,
                        deepLink, null, event.actorId(), null);
            }
            return;
        }
        for (String adminId : resolvedAdmins) {
            String eventKey = baseKey + ":" + adminId;
            saveOutbox(eventKey, post.getId(), "BLOG_SUBMITTED", adminId, post, rev, requestType, null,
                    deepLink, null, event.actorId(), null);
        }
    }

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

    private void enqueueApproved(BlogDomainEvent event) {
        if (!AuthorType.ORGANIZER.name().equals(event.authorType())) return;
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        boolean isEdit = revisions.findByPostIdOrderByVersionNumberDesc(post.getId()).stream()
                .anyMatch(r -> r.getStatus() == RevisionStatus.SUPERSEDED);
        String requestType = isEdit ? "EDIT" : "NEW_POST";
        String baseKey = "blog:APPROVED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/blog/" + post.getSlug();
        String manageDeepLink = "/organizer/my-posts";

        notifyOwnerAndDistinctAuthor(baseKey, "BLOG_APPROVED", post, rev, requestType,
                event.reason(), deepLink, manageDeepLink, event.actorId());
    }

    private void enqueueRejected(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        String requestType = post.getPublishedRevisionId() != null ? "EDIT" : "NEW_POST";
        String baseKey = "blog:REJECTED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/organizer/my-posts";

        notifyOwnerAndDistinctAuthor(baseKey, "BLOG_REJECTED", post, rev, requestType,
                event.reason(), deepLink, deepLink, event.actorId());
    }

    private void enqueueChangesRequested(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null) return;

        String requestType = post.getPublishedRevisionId() != null ? "EDIT" : "NEW_POST";
        String baseKey = "blog:CHANGES_REQUESTED:" + rev.getId() + ":v" + rev.getVersionNumber();
        String deepLink = "/organizer/my-posts";

        notifyOwnerAndDistinctAuthor(baseKey, "BLOG_CHANGES_REQUESTED", post, rev, requestType,
                event.reason(), deepLink, deepLink, event.actorId());
    }

    private void enqueueUnpublished(BlogDomainEvent event) {
        if (!AuthorType.ORGANIZER.name().equals(event.authorType())) return;
        boolean adminAction = hasText(event.reason());
        if (!adminAction) return;

        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null) return;

        long postVersion = post.getVersion() == null ? 0L : post.getVersion();
        String baseKey = "blog:UNPUBLISHED:" + post.getId() + ":"
                + (event.revisionId() == null ? "none" : event.revisionId()) + ":pv" + postVersion;
        String deepLink = "/organizer/my-posts";

        notifyOwnerAndDistinctAuthor(baseKey, "BLOG_UNPUBLISHED", post, rev, "UNPUBLISH",
                event.reason(), deepLink, deepLink, event.actorId());
    }

    private void enqueueRestored(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null) return;

        long postVersion = post.getVersion() == null ? 0L : post.getVersion();
        String baseKey = "blog:RESTORED:" + post.getId() + ":"
                + (event.revisionId() == null ? "none" : event.revisionId()) + ":pv" + postVersion;
        String deepLink = "/blog/" + post.getSlug();
        String manageDeepLink = "/organizer/my-posts";

        notifyOwnerAndDistinctAuthor(baseKey, "BLOG_RESTORED", post, rev, "RESTORE",
                event.reason(), deepLink, manageDeepLink, event.actorId());
    }

    private void enqueuePublished(BlogDomainEvent event) {
        BlogPost post = posts.findById(event.postId()).orElse(null);
        BlogRevision rev = event.revisionId() == null ? null : revisions.findById(event.revisionId()).orElse(null);
        if (post == null || rev == null || post.getAuthorType() != AuthorType.ADMIN) return;

        List<String> linkedEventIds = revisionEvents.findByRevisionIdInOrderByDisplayOrderAsc(List.of(rev.getId()))
                .stream()
                .map(RevisionEvent::getEventId)
                .filter(BlogNotificationOutboxService::hasText)
                .distinct()
                .toList();
        if (linkedEventIds.isEmpty()) {
            return;
        }

        String eventIdRef = linkedEventIds.get(0);
        List<Event> linkedEvents = eventRepository.findByIdInWithOrganizers(linkedEventIds);

        Set<String> activeProfileIds = new LinkedHashSet<>();
        Set<String> audience = new LinkedHashSet<>();
        String primaryOrgIdRef = null;
        String primaryOrgNameRef = null;

        for (Event linkedEvent : linkedEvents) {
            if (linkedEvent.getPrimaryOrganizerId() != null && !linkedEvent.getPrimaryOrganizerId().isBlank()) {
                activeProfileIds.add(linkedEvent.getPrimaryOrganizerId().trim());
                if (primaryOrgIdRef == null) {
                    primaryOrgIdRef = linkedEvent.getPrimaryOrganizerId().trim();
                }
            }
            if (linkedEvent.getOrganizers() != null) {
                for (EventOrganizer org : linkedEvent.getOrganizers()) {
                    if (org != null && hasText(org.getId()) && org.getStatus() != EventOrganizerStatus.REVOKED) {
                        activeProfileIds.add(org.getId().trim());
                        if (primaryOrgIdRef == null) {
                            primaryOrgIdRef = org.getId().trim();
                        }
                        if (primaryOrgNameRef == null && hasText(org.getName())) {
                            primaryOrgNameRef = org.getName();
                        }
                    }
                }
            }
            for (StaffAssignment sa : staffAssignmentRepository.findByEventId(linkedEvent.getId())) {
                if (sa.getStatus() == StaffAssignmentStatus.ACTIVE && hasText(sa.getUserId())
                        && (RolePermissions.of(sa.getRole()).contains(Permission.BLOG_MANAGE)
                        || sa.getRole() == StaffRole.MANAGER)) {
                    addIfNotActor(audience, sa.getUserId(), event.actorId());
                }
            }
        }

        if (!activeProfileIds.isEmpty()) {
            Map<String, EventOrganizer> activeOrgs = new LinkedHashMap<>();
            for (EventOrganizer org : eventOrganizerRepository.findByIdIn(activeProfileIds)) {
                if (org.getStatus() != EventOrganizerStatus.REVOKED) {
                    activeOrgs.put(org.getId(), org);
                    if (primaryOrgIdRef != null && primaryOrgIdRef.equals(org.getId()) && primaryOrgNameRef == null && hasText(org.getName())) {
                        primaryOrgNameRef = org.getName();
                    }
                }
            }
            for (String profileId : activeOrgs.keySet()) {
                if (audience.size() >= MAX_PUBLISHED_AUDIENCE) break;
                for (OrganizerMember member : organizerMemberRepository.findByOrganizerIdOrderByCreatedAtAsc(profileId)) {
                    if (audience.size() >= MAX_PUBLISHED_AUDIENCE) break;
                    if (member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE
                            && hasText(member.getUserId())
                            && (member.getRole() == OrganizerMemberRole.OWNER
                            || member.getRole() == OrganizerMemberRole.ADMIN
                            || member.getRole() == OrganizerMemberRole.MANAGER)) {
                        addIfNotActor(audience, member.getUserId(), event.actorId());
                    }
                }
            }
            MongoTemplate mongo = mongoTemplateProvider.getIfAvailable();
            if (mongo != null && !activeOrgs.isEmpty() && audience.size() < MAX_PUBLISHED_AUDIENCE) {
                Query followQuery = Query.query(Criteria.where("organizerId").in(activeOrgs.keySet()));
                for (OrganizerFollow follow : mongo.find(followQuery, OrganizerFollow.class)) {
                    if (audience.size() >= MAX_PUBLISHED_AUDIENCE) break;
                    addIfNotActor(audience, follow.userId(), event.actorId());
                }
            }
        }

        String deepLink = "/blog/" + post.getSlug();
        for (String recipient : audience) {
            String eventKey = "blog:PUBLISHED:" + post.getId() + ":" + rev.getId() + ":" + recipient;
            saveOutboxWithOrg(eventKey, post.getId(), "BLOG_PUBLISHED", recipient, post, rev, "PUBLISH",
                    null, deepLink, null, event.actorId(), eventIdRef, primaryOrgIdRef, primaryOrgNameRef);
        }
    }

    private void notifyOwnerAndDistinctAuthor(
            String baseKey, String eventType, BlogPost post, BlogRevision rev,
            String requestType, String reason, String deepLink, String manageDeepLink, String actorId) {
        String owner = hasText(post.getOrganizerId()) ? post.getOrganizerId().trim() : null;
        String author = hasText(post.getAuthorId()) ? post.getAuthorId().trim() : null;
        String trimmedActor = hasText(actorId) ? actorId.trim() : null;

        if (owner != null && !owner.equals(trimmedActor)) {
            saveOutbox(baseKey, post.getId(), eventType, owner, post, rev, requestType, reason,
                    deepLink, manageDeepLink, trimmedActor, null);
        }
        if (author != null && !author.equals(owner) && !author.equals(trimmedActor)) {
            String authorKey = owner != null ? baseKey + ":" + author : baseKey;
            saveOutbox(authorKey, post.getId(), eventType, author, post, rev, requestType, reason,
                    deepLink, manageDeepLink, trimmedActor, null);
        }
    }

    private void saveOutbox(String eventKey, String postId, String eventType, String recipientUserId,
                            BlogPost post, BlogRevision rev, String requestType, String reason,
                            String deepLink, String manageDeepLink, String actorId, String eventIdRef) {
        String profileId = hasText(post.getOrganizerProfileId()) ? post.getOrganizerProfileId().trim() : null;
        String orgName = null;
        if (profileId != null) {
            orgName = eventOrganizerRepository.findById(profileId)
                    .map(EventOrganizer::getName)
                    .filter(BlogNotificationOutboxService::hasText)
                    .orElse(null);
        }
        saveOutboxWithOrg(eventKey, postId, eventType, recipientUserId, post, rev, requestType, reason,
                deepLink, manageDeepLink, actorId, eventIdRef, profileId, orgName);
    }

    private void saveOutboxWithOrg(String eventKey, String postId, String eventType, String recipientUserId,
                                   BlogPost post, BlogRevision rev, String requestType, String reason,
                                   String deepLink, String manageDeepLink, String actorId, String eventIdRef,
                                   String organizerId, String organizerName) {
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
        if (hasText(reason)) {
            payload.put("reason", reason.trim());
        }
        payload.put("deepLink", deepLink);
        if (hasText(manageDeepLink)) {
            payload.put("manageDeepLink", manageDeepLink);
        }
        if (hasText(organizerId)) {
            payload.put("organizerId", organizerId);
        }
        if (hasText(organizerName)) {
            payload.put("organizerName", organizerName);
        }
        if (hasText(eventIdRef)) {
            payload.put("eventIdRef", eventIdRef);
        }
        if (hasText(actorId)) {
            payload.put("actorId", actorId);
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

    private static void addIfNotActor(Set<String> audience, String candidate, String actorId) {
        if (audience.size() >= MAX_PUBLISHED_AUDIENCE || !hasText(candidate)) return;
        String trimmed = candidate.trim();
        if (actorId != null && trimmed.equals(actorId.trim())) return;
        audience.add(trimmed);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Không thể tuần tự hóa payload outbox thông báo Blog", e);
        }
    }
}
