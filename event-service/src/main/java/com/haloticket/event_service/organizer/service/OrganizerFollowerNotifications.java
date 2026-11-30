package com.haloticket.event_service.organizer.service;

import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.service.InteractionNotificationService;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class OrganizerFollowerNotifications {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final OrganizerFollowService follows;
    private final EventOrganizerRepository organizers;
    private final OrganizerMemberRepository organizerMembers;
    private final EventRepository events;
    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final InteractionNotificationService notifications;

    @Scheduled(fixedDelayString = "${interaction.follow-notifications.poll-ms:60000}",
            initialDelayString = "${interaction.follow-notifications.poll-ms:60000}")
    @Transactional(readOnly = true)
    public void queueUpdates() {
        queueUpdates(LocalDateTime.now(VN_ZONE));
    }

    void queueUpdates(LocalDateTime now) {
        List<String> ids = follows.subscribedOrganizerIds();
        if (ids.isEmpty()) return;
        Map<String, EventOrganizer> profiles = organizers.findByIdIn(ids).stream()
                .collect(Collectors.toMap(EventOrganizer::getId, organizer -> organizer));
        ZoneId zone = VN_ZONE;
        List<BlogPost> recent = posts.findRecentFollowerPosts(ids, now.minusDays(7), now);
        List<String> revisionIds = recent.stream().map(BlogPost::getPublishedRevisionId).distinct().toList();
        Map<String, BlogRevision> published = revisions.findAllById(revisionIds).stream()
                .collect(Collectors.toMap(BlogRevision::getId, revision -> revision));
        for (BlogPost post : recent) {
            EventOrganizer profile = profiles.get(post.getOrganizerProfileId());
            BlogRevision revision = published.get(post.getPublishedRevisionId());
            if (profile == null || revision == null) continue;
            Set<String> excluded = new HashSet<>();
            if (post.getAuthorId() != null) excluded.add(post.getAuthorId());
            if (post.getOrganizerId() != null) excluded.add(post.getOrganizerId());
            for (OrganizerMember member : organizerMembers.findByOrganizerIdOrderByCreatedAtAsc(profile.getId())) {
                if (member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE && member.getUserId() != null) {
                    excluded.add(member.getUserId());
                }
            }
            for (String user : follows.recipients(profile, post.getPublishedAt().atZone(zone).toInstant(), excluded)) {
                notifications.notifyFollowedPost(user, profile, post, revision);
            }
        }

        for (Event event : events.findUpcomingFollowerSales(ids, now, now.plusHours(24))) {
            LocalDateTime saleStarts = event.getSaleStartTime();
            if (saleStarts == null) {
                saleStarts = event.getShowtimes().stream().map(EventShowtime::getSaleStartTime)
                        .filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
            }
            if (saleStarts == null || saleStarts.isBefore(now)) continue;
            var related = new LinkedHashSet<String>();
            if (event.getPrimaryOrganizerId() != null) related.add(event.getPrimaryOrganizerId());
            if (event.getOrganizers() != null) event.getOrganizers().forEach(o -> related.add(o.getId()));
            var sent = new HashSet<String>();
            for (String id : related) {
                EventOrganizer profile = profiles.get(id);
                if (profile == null) continue;
                for (String user : follows.recipients(profile, now.atZone(zone).toInstant(), event.getCreatedBy())) {
                    if (sent.add(user)) notifications.notifyFollowedSale(user, profile, event, saleStarts.atZone(zone).toInstant());
                }
            }
        }
    }
}
