package com.haloticket.event_service.organizer.service;

import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.FollowState;
import com.haloticket.event_service.organizer.entity.OrganizerFollow;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class OrganizerFollowService {
    private final OrganizerService organizers;
    private final MongoTemplate mongo;

    public FollowState state(String idOrSlug, String userId) {
        EventOrganizer organizer = organizers.resolveActiveOrganizer(idOrSlug);
        return new FollowState(mongo.exists(followQuery(organizer.getId(), userId), OrganizerFollow.class));
    }

    public FollowState setFollowing(String idOrSlug, String userId, boolean following) {
        EventOrganizer organizer = organizers.resolveActiveOrganizer(idOrSlug);
        Query query = followQuery(organizer.getId(), userId);
        if (following) {
            mongo.upsert(query, new Update().setOnInsert("organizerId", organizer.getId())
                    .setOnInsert("userId", userId).setOnInsert("followedAt", Instant.now()), OrganizerFollow.class);
        } else {
            mongo.remove(query, OrganizerFollow.class);
        }
        return new FollowState(following);
    }

    List<String> subscribedOrganizerIds() {
        return mongo.findDistinct(new Query(), "organizerId", OrganizerFollow.class, String.class);
    }

    List<String> recipients(EventOrganizer organizer, Instant before, String excludedUserId) {
        if (organizer.getStatus() == EventOrganizerStatus.REVOKED) return List.of();
        Query subscribed = Query.query(Criteria.where("organizerId").is(organizer.getId()).and("followedAt").lte(before));
        return mongo.find(subscribed, OrganizerFollow.class).stream().map(OrganizerFollow::userId)
                .filter(user -> !user.equals(excludedUserId)).toList();
    }

    private static Query followQuery(String organizerId, String userId) {
        return Query.query(Criteria.where("_id").is(organizerId.length() + ":" + organizerId + userId));
    }
}
