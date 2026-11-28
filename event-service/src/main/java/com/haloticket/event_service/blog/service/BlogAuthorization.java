package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.shared.authz.EventPermissions;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.authz.RolePermissions;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.model.BlogModel;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionEventRepository;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Phân quyền phía BTC cho bài viết Blog:
 * <ul>
 *   <li>Quyền sở hữu ổn định: {@code organizerId} được gán một lần từ định danh server-side và không bao giờ đổi.</li>
 *   <li>Phạm vi sự kiện: hợp các sự kiện của phiên bản mới nhất và đang xuất bản; thành viên không phải chủ sở hữu chỉ truy cập được
 *       khi phạm vi khác rỗng và có {@code BLOG_MANAGE} trên toàn bộ sự kiện đó.</li>
 *   <li>Thao tác ghi đòi hỏi quyền {@code BLOG_MANAGE} trên cả sự kiện cũ lẫn sự kiện mới để ngăn mở rộng quyền qua việc đổi eventId.</li>
 *   <li>Truy cập trái phép trả 404 thay vì 403 để tránh dò ID bài viết.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class BlogAuthorization {
    private final EventPermissions permissions;
    private final BlogRevisionEventRepository eventLinks;
    private final BlogPostRepository posts;
    private final StaffAssignmentRepository assignments;

    /** Events linked to the latest or the published revision of the post. */
    public Set<String> scopeEventIds(BlogPost post) {
        List<String> revisionIds = new ArrayList<>(2);
        if (post.getLatestRevisionId() != null) revisionIds.add(post.getLatestRevisionId());
        if (post.getPublishedRevisionId() != null) revisionIds.add(post.getPublishedRevisionId());
        if (revisionIds.isEmpty()) return Set.of();
        return eventLinks.findByRevisionIdInOrderByDisplayOrderAsc(revisionIds).stream()
                .map(RevisionEvent::getEventId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Events on which the caller holds an active role that carries BLOG_MANAGE. */
    public Set<String> manageableEventIds(BlogActor actor) {
        List<StaffRole> roles = Arrays.stream(StaffRole.values())
                .filter(role -> RolePermissions.of(role).contains(Permission.BLOG_MANAGE)).toList();
        return new HashSet<>(posts.manageableEventIds(actor.userId(), StaffAssignmentStatus.ACTIVE, roles));
    }

    /** True when the caller holds BLOG_MANAGE on the event (false for unknown events). */
    public boolean canManageEvent(BlogActor actor, String eventId) {
        try {
            return permissions.forUser(actor.userId(), eventId, false).has(Permission.BLOG_MANAGE);
        } catch (ResponseStatusException unknownEvent) {
            return false;
        }
    }

    private boolean memberOfAll(BlogActor actor, Set<String> scope) {
        return !scope.isEmpty() && scope.stream().allMatch(event -> canManageEvent(actor, event));
    }

    public boolean isOwner(BlogPost post, BlogActor actor) {
        return post.getOrganizerId() != null && post.getOrganizerId().equals(actor.userId());
    }

    /**
     * Checks that the caller may create a post linking the given events and returns the stable owning organizer id.
     * A post without events needs an eligible organizer. With events the caller needs BLOG_MANAGE on each; a caller who is not
     * an eligible organizer must be a member of events that share one owner, and the post then belongs to that owner.
     */
    public String requireCreate(BlogActor actor, Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            if (!actor.eligibleOrganizer()) throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_ORGANIZER_NOT_ELIGIBLE");
            return actor.userId();
        }
        for (String eventId : eventIds) requireManage(actor, eventId);
        if (actor.eligibleOrganizer()) return actor.userId();
        Set<String> owners = eventIds.stream().map(this::ownerOf).collect(Collectors.toSet());
        if (owners.size() != 1 || owners.contains(null)) throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_OWNER_UNRESOLVED");
        return owners.iterator().next();
    }

    private String ownerOf(String eventId) {
        return assignments.findByEventId(eventId).stream()
                .filter(a -> a.getRole() == StaffRole.OWNER && a.getStatus() == StaffAssignmentStatus.ACTIVE)
                .map(a -> a.getUserId()).findFirst().orElse(null);
    }

    /** The caller may see the post (owner, or member of every event in scope); otherwise 404. */
    public void requireVisible(BlogPost post, BlogActor actor) {
        if (post.getAuthorType() != BlogModel.AuthorType.ORGANIZER) throw new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND");
        if (isOwner(post, actor)) return;
        if (memberOfAll(actor, scopeEventIds(post))) return;
        throw new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND");
    }

    /**
     * The caller may change the draft or submit it, with {@code newEventIds} as the events of the resulting revision.
     * BLOG_MANAGE is required on every event of the old scope and of the new set.
     */
    public void requireEdit(BlogPost post, BlogActor actor, Collection<String> newEventIds) {
        requireVisible(post, actor);
        Set<String> scope = scopeEventIds(post);
        boolean ownerWrite = isOwner(post, actor) && actor.eligibleOrganizer();
        if (!ownerWrite && !memberOfAll(actor, scope)) throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_ORGANIZER_NOT_ELIGIBLE");
        Set<String> all = new LinkedHashSet<>(scope);
        all.addAll(newEventIds);
        for (String eventId : all) requireManage(actor, eventId);
    }

    /** Creating or linking requires BLOG_MANAGE on the event, otherwise 403 {@code BLOG_EVENT_FORBIDDEN}. */
    public void requireManage(BlogActor actor, String eventId) {
        if (!canManageEvent(actor, eventId)) throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_EVENT_FORBIDDEN", "event " + eventId);
    }
}
