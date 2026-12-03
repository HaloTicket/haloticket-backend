package com.haloticket.notification_service.repository;

import com.haloticket.notification_service.entity.Notification;
import com.haloticket.notification_service.enums.InboxCategory;
import com.haloticket.notification_service.enums.InboxChannel;
import com.haloticket.notification_service.enums.NotificationChannel;
import com.haloticket.notification_service.enums.NotificationPriority;
import com.haloticket.notification_service.enums.NotificationSource;
import com.haloticket.notification_service.enums.NotificationStatus;
import com.haloticket.notification_service.enums.NotificationVisibility;
import com.haloticket.notification_service.service.NotificationCategoryResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

@Repository
@RequiredArgsConstructor
public class NotificationUpdates {
    private static final Sort NEWEST = Sort.by(Sort.Direction.DESC, "createdAt", "id");
    private static final FindAndModifyOptions RETURN_UPDATED = FindAndModifyOptions.options().returnNew(true);
    private static final int MAX_AGGREGATED_ACTORS = 5;
    private static final int MAX_CAS_ATTEMPTS = 64;
    private static final int MAX_SEARCH_LENGTH = 150;

    private final MongoTemplate mongo;

    public record AggregateState(int count, List<String> actors) {}

    public record AggregatePayload(String title, String message, String variablesJson) {}

    public record AggregateResult(Notification notification, boolean broadcast) {}

    public record InboxPageResult(
            List<Notification> items,
            int page,
            int size,
            long total,
            int totalPages,
            long unreadCount,
            Map<InboxCategory, Long> countsByCategory
    ) {}

    public List<Notification> inbox(Collection<String> aliases, InboxChannel channel) {
        return mongo.find(visibleInbox(aliases, channel).with(NEWEST), Notification.class);
    }

    public InboxPageResult inboxPage(
            Collection<String> aliases,
            InboxChannel channel,
            String status,
            InboxCategory category,
            String organizerId,
            String queryText,
            int page,
            int size
    ) {
        String normalizedStatus = normalizeStatus(status);
        String search = queryText == null ? "" : queryText.strip();
        if (search.length() > MAX_SEARCH_LENGTH) {
            throw new IllegalArgumentException("Search exceeds 150 characters");
        }

        List<Criteria> criteria = new ArrayList<>();
        criteria.add(visibleInboxCriteria(aliases, channel));
        if ("UNREAD".equals(normalizedStatus)) {
            criteria.add(Criteria.where("readStatus").ne(true));
        } else if ("READ".equals(normalizedStatus)) {
            criteria.add(Criteria.where("readStatus").is(true));
        }
        if (category != null) {
            criteria.add(NotificationCategoryResolver.matchesCategory(category));
        }
        if (organizerId != null && !organizerId.isBlank()) {
            criteria.add(Criteria.where("organizerId").is(organizerId.strip()));
        }
        if (!search.isEmpty()) {
            Pattern literal = Pattern.compile(Pattern.quote(search), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            criteria.add(new Criteria().orOperator(
                    Criteria.where("title").regex(literal),
                    Criteria.where("message").regex(literal),
                    Criteria.where("eventTitle").regex(literal),
                    Criteria.where("organizerName").regex(literal)
            ));
        }

        Query filtered = Query.query(criteria.size() == 1
                ? criteria.getFirst()
                : new Criteria().andOperator(criteria.toArray(Criteria[]::new)));

        long total = mongo.count(filtered, Notification.class);
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size, 1, 100);
        List<Notification> items = mongo.find(
                filtered.with(NEWEST).skip((long) safePage * safeSize).limit(safeSize),
                Notification.class);
        int totalPages = total == 0 ? 0 : (int) ((total + safeSize - 1) / safeSize);

        return new InboxPageResult(
                items,
                safePage,
                safeSize,
                total,
                totalPages,
                unreadCount(aliases, channel),
                countsByCategory(aliases, channel)
        );
    }

    public long unreadCount(Collection<String> aliases, InboxChannel channel) {
        Query query = visibleInbox(aliases, channel).addCriteria(Criteria.where("readStatus").ne(true));
        return mongo.count(query, Notification.class);
    }

    public Map<InboxCategory, Long> countsByCategory(Collection<String> aliases, InboxChannel channel) {
        Map<InboxCategory, Long> counts = new EnumMap<>(InboxCategory.class);
        Criteria base = visibleInboxCriteria(aliases, channel);
        for (InboxCategory category : InboxCategory.values()) {
            Query query = Query.query(new Criteria().andOperator(base, NotificationCategoryResolver.matchesCategory(category)));
            counts.put(category, mongo.count(query, Notification.class));
        }
        return counts;
    }

    public Notification markRead(String id, Collection<String> aliases) {
        Query query = visibleInbox(aliases, InboxChannel.ALL).addCriteria(Criteria.where("id").is(id));
        return mongo.findAndModify(query, Update.update("readStatus", true), RETURN_UPDATED, Notification.class);
    }

    public Notification markUnread(String id, Collection<String> aliases) {
        Query query = visibleInbox(aliases, InboxChannel.ALL).addCriteria(Criteria.where("id").is(id));
        return mongo.findAndModify(query, Update.update("readStatus", false), RETURN_UPDATED, Notification.class);
    }

    public List<Notification> markAllRead(Collection<String> aliases, Instant startedAt, InboxChannel channel) {
        var eligible = new Criteria().orOperator(Criteria.where("createdAt").lt(startedAt),
                Criteria.where("createdAt").is(null));
        Query query = visibleInbox(aliases, channel).addCriteria(eligible);
        mongo.updateMulti(query, Update.update("readStatus", true), Notification.class);
        return inbox(aliases, channel);
    }

    public List<Notification> markAllRead(Collection<String> aliases, Instant startedAt) {
        return markAllRead(aliases, startedAt, InboxChannel.PUBLIC);
    }

    public boolean softDelete(String id, Collection<String> aliases) {
        Query owned = Query.query(Criteria.where("id").is(id)
                .and("userId").in(aliases).ne("ADMIN"));
        Update deleteUpdate = new Update().set("deletedAt", Instant.now()).unset("activeGroup");
        var changed = mongo.updateFirst(Query.of(owned).addCriteria(Criteria.where("deletedAt").is(null)),
                deleteUpdate, Notification.class);
        return changed.getMatchedCount() != 0 || mongo.exists(owned, Notification.class);
    }

    public Notification setStatus(String id, NotificationStatus status) {
        Update update = Update.update("status", status);
        if (status == NotificationStatus.SENT) {
            update.set("sentAt", Instant.now());
        }
        return mongo.findAndModify(Query.query(Criteria.where("id").is(id)
                        .and("visibility").ne(NotificationVisibility.STAFF)), update,
                RETURN_UPDATED, Notification.class);
    }

    public AggregateResult publishOrAggregate(
            String eventId,
            String userId,
            String groupKey,
            String type,
            InboxCategory inboxCategory,
            String organizerId,
            String organizerName,
            String eventTitle,
            String actorName,
            Instant now,
            Duration window,
            Function<AggregateState, AggregatePayload> formatter
    ) {
        return publishOrAggregate(
                eventId, userId, groupKey, type, inboxCategory, organizerId, organizerName, eventTitle,
                actorName, now, window, NotificationVisibility.PUBLIC, formatter);
    }

    public AggregateResult publishOrAggregate(
            String eventId,
            String userId,
            String groupKey,
            String type,
            InboxCategory inboxCategory,
            String organizerId,
            String organizerName,
            String eventTitle,
            String actorName,
            Instant now,
            Duration window,
            NotificationVisibility visibility,
            Function<AggregateState, AggregatePayload> formatter
    ) {
        NotificationVisibility resolvedVisibility = visibility == null ? NotificationVisibility.PUBLIC : visibility;
        String effectiveEventId = (eventId == null || eventId.isBlank()) ? UUID.randomUUID().toString() : eventId;
        Notification alreadyProcessed = findByAnyEventId(effectiveEventId);
        if (alreadyProcessed != null) {
            return new AggregateResult(alreadyProcessed, false);
        }

        Instant timestamp = now == null ? Instant.now() : now;
        Duration effectiveWindow = window == null || window.isNegative() || window.isZero()
                ? Duration.ofMinutes(15)
                : window;
        Instant cutoff = timestamp.minus(effectiveWindow);

        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Query activeQuery = Query.query(Criteria.where("userId").is(userId)
                    .and("groupKey").is(groupKey)
                    .and("activeGroup").is(true)
                    .and("deletedAt").is(null));
            Notification active = mongo.findOne(activeQuery, Notification.class);

            if (active != null) {
                if (active.getAggregatedEventIds() != null && active.getAggregatedEventIds().contains(effectiveEventId)) {
                    return new AggregateResult(active, false);
                }
                if (active.getWindowStartAt() != null && active.getWindowStartAt().isBefore(cutoff)) {
                    mongo.updateFirst(
                            Query.query(Criteria.where("id").is(active.getId())
                                    .and("activeGroup").is(true)
                                    .and("windowStartAt").lt(cutoff)),
                            new Update().unset("activeGroup"),
                            Notification.class);
                    continue;
                }

                int currentCount = active.getAggregatedCount() == null ? 1 : active.getAggregatedCount();
                int nextCount = currentCount + 1;
                List<String> nextActors = mergeActors(active.getAggregatedActors(), actorName, MAX_AGGREGATED_ACTORS);
                AggregatePayload payload = formatter.apply(new AggregateState(nextCount, nextActors));

                Query casQuery = Query.query(Criteria.where("id").is(active.getId())
                        .and("activeGroup").is(true)
                        .and("deletedAt").is(null)
                        .and("aggregatedCount").is(active.getAggregatedCount())
                        .and("aggregatedEventIds").ne(effectiveEventId));
                Update casUpdate = new Update()
                        .set("aggregatedCount", nextCount)
                        .set("aggregatedActors", nextActors)
                        .push("aggregatedEventIds", effectiveEventId)
                        .set("readStatus", false)
                        .set("createdAt", timestamp)
                        .set("lastAggregatedAt", timestamp)
                        .set("title", payload.title())
                        .set("message", payload.message())
                        .set("variablesJson", payload.variablesJson())
                        .set("inboxCategory", inboxCategory)
                        .set("visibility", resolvedVisibility);
                if (resolvedVisibility == NotificationVisibility.STAFF) {
                    casUpdate.set("source", NotificationSource.ORGANIZER);
                }
                if (organizerId != null && !organizerId.isBlank()) {
                    casUpdate.set("organizerId", organizerId.trim());
                }
                if (organizerName != null && !organizerName.isBlank()) {
                    casUpdate.set("organizerName", organizerName.trim());
                }
                if (eventTitle != null && !eventTitle.isBlank()) {
                    casUpdate.set("eventTitle", eventTitle.trim());
                }

                try {
                    Notification updated = mongo.findAndModify(casQuery, casUpdate, RETURN_UPDATED, Notification.class);
                    if (updated != null) {
                        return new AggregateResult(updated, true);
                    }
                } catch (DuplicateKeyException collision) {
                    Notification existing = findByAnyEventId(effectiveEventId);
                    if (existing != null) {
                        return new AggregateResult(existing, false);
                    }
                    throw collision;
                }

                Notification existing = findByAnyEventId(effectiveEventId);
                if (existing != null) {
                    return new AggregateResult(existing, false);
                }
                continue;
            }

            List<String> actors = mergeActors(List.of(), actorName, MAX_AGGREGATED_ACTORS);
            AggregatePayload payload = formatter.apply(new AggregateState(1, actors));
            Notification fresh = Notification.builder()
                    .id(UUID.randomUUID().toString())
                    .eventId(effectiveEventId)
                    .userId(userId)
                    .type(type)
                    .inboxCategory(inboxCategory)
                    .organizerId(blankToNull(organizerId))
                    .organizerName(blankToNull(organizerName))
                    .eventTitle(blankToNull(eventTitle))
                    .groupKey(groupKey)
                    .activeGroup(true)
                    .aggregatedCount(1)
                    .aggregatedActors(actors)
                    .aggregatedEventIds(List.of(effectiveEventId))
                    .windowStartAt(timestamp)
                    .lastAggregatedAt(timestamp)
                    .title(payload.title())
                    .message(payload.message())
                    .variablesJson(payload.variablesJson())
                    .visibility(resolvedVisibility)
                    .source(resolvedVisibility == NotificationVisibility.STAFF ? NotificationSource.ORGANIZER : null)
                    .priority(NotificationPriority.NORMAL)
                    .readStatus(false)
                    .channel(NotificationChannel.PUSH)
                    .status(NotificationStatus.SENT)
                    .createdAt(timestamp)
                    .sentAt(timestamp)
                    .build();
            try {
                Notification inserted = mongo.insert(fresh);
                return new AggregateResult(inserted, true);
            } catch (DuplicateKeyException collision) {
                Notification existing = findByAnyEventId(effectiveEventId);
                if (existing != null) {
                    return new AggregateResult(existing, false);
                }
                // Một lệnh chèn song song đã giữ vị trí activeGroup; thử lại để gộp vào bản ghi đó.
            }
        }

        throw new IllegalStateException("Failed to aggregate notification after CAS retries for groupKey " + groupKey);
    }

    private Notification findByAnyEventId(String eventId) {
        return mongo.findOne(Query.query(new Criteria().orOperator(
                Criteria.where("eventId").is(eventId),
                Criteria.where("aggregatedEventIds").is(eventId)
        )), Notification.class);
    }

    private static List<String> mergeActors(List<String> existing, String actorName, int maxActors) {
        LinkedHashSet<String> actors = new LinkedHashSet<>();
        if (existing != null) {
            for (String item : existing) {
                if (item != null && !item.isBlank()) {
                    actors.add(item.trim());
                    if (actors.size() >= maxActors) {
                        break;
                    }
                }
            }
        }
        if (actorName != null && !actorName.isBlank() && actors.size() < maxActors) {
            actors.add(actorName.trim());
        }
        return List.copyOf(actors);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "ALL";
        }
        String normalized = status.strip().toUpperCase(Locale.ROOT);
        if (!"ALL".equals(normalized) && !"UNREAD".equals(normalized) && !"READ".equals(normalized)) {
            throw new IllegalArgumentException("Unsupported status filter: " + status);
        }
        return normalized;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Criteria visibleInboxCriteria(Collection<String> aliases, InboxChannel channel) {
        var criteria = Criteria.where("userId").in(aliases).and("deletedAt").is(null);
        return switch (channel) {
            case ALL -> criteria;
            case STAFF -> criteria.and("visibility").is(NotificationVisibility.STAFF);
            case PUBLIC -> criteria.and("visibility").in(NotificationVisibility.PUBLIC, null);
        };
    }

    private static Query visibleInbox(Collection<String> aliases, InboxChannel channel) {
        return Query.query(visibleInboxCriteria(aliases, channel));
    }
}
