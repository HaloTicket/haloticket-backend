package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.config.InteractionMongoTx;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.ReplyStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.ReviewReplyRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Quản lý Review & Phản hồi trong phạm vi quyền của Ban tổ chức và thành viên sự kiện. */
@Service
@RequiredArgsConstructor
public class OrganizerReviewService {

    private final ReviewRepository reviewRepository;
    private final ReviewReplyRepository replyRepository;
    private final EventRepository eventRepository;
    private final OrganizerAccessService organizerAccessService;
    private final InteractionHelper helper;
    private final InteractionPublicCache cache;
    private final InteractionNotificationService notificationService;
    private final InteractionMongoTx interactionMongoTx;
    private final MongoTemplate mongoTemplate;

    public PageResult<OrganizerReviewItem> listScopedReviews(
            String userId, String organizerId, String eventId, Integer rating, String replyStatus,
            String keyword, LocalDate dateFrom, LocalDate dateTo, String sortBy, String sortDirection,
            int page, int pageSize) {
        return listScopedReviews(userId, organizerId, eventId, rating, replyStatus, keyword,
                dateFrom, dateTo, sortBy, sortDirection, page, pageSize, null);
    }

    public PageResult<OrganizerReviewItem> listScopedReviews(
            String userId, String organizerId, String eventId, Integer rating, String replyStatus,
            String keyword, LocalDate dateFrom, LocalDate dateTo, String sortBy, String sortDirection,
            int page, int pageSize, String focusId) {
        Set<String> allowedEventIds = scopedEventIds(userId, organizerId, eventId);
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);
        boolean hasFocus = focusId != null && !focusId.isBlank();
        if (allowedEventIds.isEmpty()) {
            if (hasFocus) {
                throw new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND");
            }
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }

        List<Criteria> criteria = buildCriteria(allowedEventIds, rating, replyStatus, keyword, dateFrom, dateTo);
        if (hasFocus) {
            safePage = resolveFocusedPage(focusId.trim(), criteria, sortBy, sortDirection, safeSize);
        }
        Criteria combined = new Criteria().andOperator(criteria.toArray(new Criteria[0]));
        long total = mongoTemplate.count(new Query(combined), ReviewDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }

        Sort sort = buildSort(sortBy, sortDirection);
        List<ReviewDocument> docs = mongoTemplate.find(
                new Query(combined).with(PageRequest.of(safePage, safeSize, sort)), ReviewDocument.class);
        return InteractionHelper.pageResult(mapItems(docs), safePage, safeSize, total);
    }

    public OrganizerReviewSummaryDto getScopedSummary(String userId, String organizerId, String eventId) {
        Set<String> allowedEventIds = scopedEventIds(userId, organizerId, eventId);
        if (allowedEventIds.isEmpty()) {
            return new OrganizerReviewSummaryDto(0, null, 0, 0, 0.0);
        }
        Criteria combined = new Criteria().andOperator(
                Criteria.where("eventId").in(allowedEventIds),
                Criteria.where("status").is(ReviewStatus.PUBLISHED)
        );
        List<ReviewDocument> docs = mongoTemplate.find(new Query(combined), ReviewDocument.class);
        long total = docs.size();
        if (total == 0) {
            return new OrganizerReviewSummaryDto(0, null, 0, 0, 0.0);
        }
        long sum = 0;
        long replied = 0;
        for (ReviewDocument d : docs) {
            if (d.getRating() != null) sum += d.getRating();
            if (d.getReplyCount() > 0) replied++;
        }
        long unreplied = total - replied;
        double avg = Math.round((sum * 10.0) / total) / 10.0;
        double replyRate = Math.round((replied * 1000.0) / total) / 10.0;
        return new OrganizerReviewSummaryDto(total, avg, replied, unreplied, replyRate);
    }

    public PageResult<OrganizerReviewItem> listEventReviewsForOrganizer(
            String eventId, String userId, Integer rating, String replyStatus, String keyword,
            LocalDate dateFrom, LocalDate dateTo, String sortBy, String sortDirection, int page, int pageSize) {
        return listEventReviewsForOrganizer(eventId, userId, rating, replyStatus, keyword,
                dateFrom, dateTo, sortBy, sortDirection, page, pageSize, null);
    }

    public PageResult<OrganizerReviewItem> listEventReviewsForOrganizer(
            String eventId, String userId, Integer rating, String replyStatus, String keyword,
            LocalDate dateFrom, LocalDate dateTo, String sortBy, String sortDirection, int page, int pageSize, String focusId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        boolean allowed = organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.REVIEW_READ, OrganizerPermission.REVIEW_READ, EventAccessService.isPlatformAdmin());
        if (!allowed) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        List<Criteria> criteria = buildCriteria(Set.of(eventId), rating, replyStatus, keyword, dateFrom, dateTo);
        if (focusId != null && !focusId.isBlank()) {
            safePage = resolveFocusedPage(focusId.trim(), criteria, sortBy, sortDirection, safeSize);
        }
        Criteria combined = new Criteria().andOperator(criteria.toArray(new Criteria[0]));
        long total = mongoTemplate.count(new Query(combined), ReviewDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }
        List<ReviewDocument> docs = mongoTemplate.find(
                new Query(combined).with(PageRequest.of(safePage, safeSize, buildSort(sortBy, sortDirection))),
                ReviewDocument.class);
        return InteractionHelper.pageResult(mapItems(docs), safePage, safeSize, total);
    }

    public ReviewReplyDto createReply(String reviewId, String userId, String rawContent) {
        String content = InteractionHelper.requireContent(rawContent);
        ReviewDocument review = reviewRepository.findById(reviewId)
                .filter(r -> r.getStatus() != ReviewStatus.DELETED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
        Event event = eventRepository.findById(review.getEventId())
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));

        if (!organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.REVIEW_REPLY, OrganizerPermission.REVIEW_REPLY, EventAccessService.isPlatformAdmin())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        String authoritativeOrgId = review.getOrganizerId() != null && !review.getOrganizerId().isBlank()
                ? review.getOrganizerId()
                : OrganizerAccessService.resolvePrimaryOrganizerId(event);
        Instant now = Instant.now();

        Optional<ReviewReplyDocument> existingOpt = replyRepository.findByReviewId(reviewId);
        ReviewReplyDocument draftReply;
        if (existingOpt.isPresent()) {
            ReviewReplyDocument existing = existingOpt.get();
            if (existing.getStatus() != ReplyStatus.DELETED) {
                throw new InteractionException(HttpStatus.CONFLICT, "REPLY_ALREADY_EXISTS", "Đánh giá này đã có phản hồi");
            }
            existing.setOrganizerId(authoritativeOrgId);
            existing.setAuthorId(userId);
            existing.setContent(content);
            existing.setStatus(ReplyStatus.PUBLISHED);
            existing.setHiddenReason(null);
            existing.setDeletedAt(null);
            existing.setUpdatedAt(now);
            existing.setVersion(existing.getVersion() + 1);
            draftReply = existing;
        } else {
            draftReply = ReviewReplyDocument.builder()
                    .reviewId(reviewId)
                    .organizerId(authoritativeOrgId)
                    .authorId(userId)
                    .content(content)
                    .status(ReplyStatus.PUBLISHED)
                    .pendingReportCount(0)
                    .version(1L)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }

        draftReply.setRisk(InteractionRisk.queued(false));
        ReviewReplyDocument reply;
        try {
            reply = interactionMongoTx.execute(() -> {
                ReviewReplyDocument persisted;
                try {
                    persisted = replyRepository.save(draftReply);
                } catch (DuplicateKeyException dup) {
                    throw new InteractionException(HttpStatus.CONFLICT, "REPLY_ALREADY_EXISTS", "Đánh giá này đã có phản hồi");
                }
                mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(review.getId())),
                        Update.update("replyCount", 1), ReviewDocument.class);
                notificationService.notifyReviewReplied(event, review, persisted, userId);
                return persisted;
            });
        } catch (RuntimeException ex) {
            if (InteractionMongoTx.isWriteConflict(ex)) {
                throw new InteractionException(HttpStatus.CONFLICT, "REPLY_ALREADY_EXISTS", "Đánh giá này đã có phản hồi");
            }
            throw ex;
        }

        cache.evictEventAndOrganizer(review.getEventId(), authoritativeOrgId);

        EventOrganizer org = authoritativeOrgId == null
                ? null : helper.organizersById(List.of(authoritativeOrgId)).get(authoritativeOrgId);
        return helper.toReplyDto(reply, org);
    }

    public ReviewReplyDto updateReply(String reviewId, String userId, String rawContent) {
        String content = InteractionHelper.requireContent(rawContent);
        ReviewDocument review = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
        Event event = eventRepository.findById(review.getEventId())
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));

        if (!organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.REVIEW_REPLY_UPDATE, OrganizerPermission.REVIEW_REPLY_UPDATE, EventAccessService.isPlatformAdmin())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        ReviewReplyDocument reply = replyRepository.findByReviewId(reviewId)
                .filter(r -> r.getStatus() != ReplyStatus.DELETED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REPLY_NOT_FOUND"));
        reply = mongoTemplate.findAndModify(Query.query(Criteria.where("_id").is(reply.getId()).and("status").ne(ReplyStatus.DELETED)),
                new Update().set("content", content).set("authorId", userId).set("risk", InteractionRisk.queued(true))
                        .inc("version", 1).set("updatedAt", Instant.now()),
                FindAndModifyOptions.options().returnNew(true), ReviewReplyDocument.class);
        if (reply == null) throw new InteractionException(HttpStatus.NOT_FOUND, "REPLY_NOT_FOUND");

        cache.evictEventAndOrganizer(review.getEventId(), review.getOrganizerId());

        EventOrganizer org = reply.getOrganizerId() == null
                ? null : helper.organizersById(List.of(reply.getOrganizerId())).get(reply.getOrganizerId());
        return helper.toReplyDto(reply, org);
    }

    public void deleteReply(String reviewId, String userId) {
        ReviewDocument review = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
        Event event = eventRepository.findById(review.getEventId())
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));

        if (!organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.REVIEW_REPLY_DELETE, OrganizerPermission.REVIEW_REPLY_DELETE, EventAccessService.isPlatformAdmin())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        ReviewReplyDocument reply = replyRepository.findByReviewId(reviewId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REPLY_NOT_FOUND"));
        if (reply.getStatus() == ReplyStatus.DELETED) {
            return;
        }
        Instant now = Instant.now();
        interactionMongoTx.run(() -> {
            var deleted = mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(reply.getId()).and("status").ne(ReplyStatus.DELETED)),
                    Update.update("status", ReplyStatus.DELETED).set("deletedAt", now).set("updatedAt", now), ReviewReplyDocument.class);
            if (deleted.getModifiedCount() > 0) {
                mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(review.getId())),
                        Update.update("replyCount", 0), ReviewDocument.class);
            }
        });
        cache.evictEventAndOrganizer(review.getEventId(), review.getOrganizerId());
    }

    private Set<String> scopedEventIds(String userId, String organizerId, String eventId) {
        Set<String> allowed = organizerAccessService.accessibleEventIdsForInteraction(
                userId, Permission.REVIEW_READ, OrganizerPermission.REVIEW_READ);
        if (allowed.isEmpty()) {
            return Set.of();
        }
        Set<String> filtered = new LinkedHashSet<>(allowed);
        if (organizerId != null && !organizerId.isBlank()) {
            Set<String> orgEvents = new HashSet<>(eventRepository.findEventIdsByOrganizerIds(List.of(organizerId.trim())));
            filtered.retainAll(orgEvents);
        }
        if (eventId != null && !eventId.isBlank()) {
            if (filtered.contains(eventId.trim())) {
                return Set.of(eventId.trim());
            }
            return Set.of();
        }
        return filtered;
    }

    private static List<Criteria> buildCriteria(
            Set<String> eventIds, Integer rating, String replyStatus, String keyword, LocalDate dateFrom, LocalDate dateTo) {
        List<Criteria> criteria = new ArrayList<>();
        criteria.add(Criteria.where("eventId").in(eventIds));
        criteria.add(Criteria.where("status").is(ReviewStatus.PUBLISHED));
        if (rating != null && rating >= 1 && rating <= 5) {
            criteria.add(Criteria.where("rating").is(rating));
        }
        if ("REPLIED".equalsIgnoreCase(replyStatus)) {
            criteria.add(Criteria.where("replyCount").gt(0));
        } else if ("UNREPLIED".equalsIgnoreCase(replyStatus)) {
            criteria.add(Criteria.where("replyCount").lte(0));
        }
        if (keyword != null && !keyword.isBlank()) {
            criteria.add(Criteria.where("content").regex(Pattern.quote(keyword.trim()), "i"));
        }
        if (dateFrom != null || dateTo != null) {
            Criteria dateCrit = Criteria.where("createdAt");
            if (dateFrom != null) {
                dateCrit = dateCrit.gte(dateFrom.atStartOfDay(ZoneId.systemDefault()).toInstant());
            }
            if (dateTo != null) {
                dateCrit = dateCrit.lt(dateTo.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant());
            }
            criteria.add(dateCrit);
        }
        return criteria;
    }

    private int resolveFocusedPage(
            String focusId, List<Criteria> baseCriteria, String sortBy, String sortDirection, int pageSize) {
        ReviewDocument review = reviewRepository.findById(focusId).orElse(null);
        if (review == null) {
            ReviewReplyDocument reply = replyRepository.findById(focusId)
                    .filter(r -> r.getStatus() == ReplyStatus.PUBLISHED)
                    .orElse(null);
            if (reply != null && reply.getReviewId() != null) {
                review = reviewRepository.findById(reply.getReviewId()).orElse(null);
            }
        }
        if (review == null || !InteractionHelper.existsWithId(mongoTemplate, baseCriteria, review.getId(), ReviewDocument.class)) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND");
        }
        boolean asc = "ASC".equalsIgnoreCase(sortDirection);
        boolean byRating = "rating".equalsIgnoreCase(sortBy);
        String field = byRating ? "rating" : "createdAt";
        Object value = byRating ? review.getRating() : review.getCreatedAt();
        Sort.Direction dir = asc ? Sort.Direction.ASC : Sort.Direction.DESC;
        long rank = InteractionHelper.countBefore(
                mongoTemplate,
                baseCriteria,
                List.of(new InteractionHelper.SortOrderValue(field, dir, value)),
                review.getId(),
                ReviewDocument.class);
        return (int) (rank / pageSize);
    }

    private static Sort buildSort(String sortBy, String sortDirection) {
        boolean asc = "ASC".equalsIgnoreCase(sortDirection);
        String field = "rating".equalsIgnoreCase(sortBy) ? "rating" : "createdAt";
        Sort.Order primary = asc ? Sort.Order.asc(field) : Sort.Order.desc(field);
        return Sort.by(primary, Sort.Order.asc("_id"));
    }

    private List<OrganizerReviewItem> mapItems(List<ReviewDocument> docs) {
        Set<String> eventIds = docs.stream().map(ReviewDocument::getEventId).collect(Collectors.toSet());
        Set<String> orgIds = docs.stream().map(ReviewDocument::getOrganizerId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> userIds = docs.stream().map(ReviewDocument::getUserId).collect(Collectors.toSet());
        List<String> reviewIds = docs.stream().map(ReviewDocument::getId).toList();

        Map<String, Event> eventsMap = helper.eventsById(eventIds);
        Map<String, EventOrganizer> orgsMap = helper.organizersById(orgIds);
        Map<String, InternalUserResponse> usersMap = helper.usersById(userIds);
        Map<String, ReviewReplyDocument> repliesMap = replyRepository
                .findByReviewIdInAndStatus(reviewIds, ReplyStatus.PUBLISHED)
                .stream()
                .collect(Collectors.toMap(ReviewReplyDocument::getReviewId, r -> r, (a, b) -> a));

        return docs.stream().map(d -> {
            Event ev = eventsMap.get(d.getEventId());
            EventOrganizer org = orgsMap.get(d.getOrganizerId());
            InternalUserResponse user = usersMap.get(d.getUserId());
            ReviewReplyDocument reply = repliesMap.get(d.getId());
            String thumb = ev != null ? (ev.getThumbnailUrl() != null ? ev.getThumbnailUrl() : ev.getBannerUrl()) : null;
            return new OrganizerReviewItem(
                    d.getId(),
                    d.getEventId(),
                    ev != null ? ev.getTitle() : null,
                    thumb,
                    d.getOrganizerId(),
                    InteractionHelper.displayOrganizerName(org),
                    InteractionHelper.displayUserName(user, "Khách hàng"),
                    d.getAttendanceReference() != null,
                    d.getRating(),
                    d.getContent(),
                    helper.toMediaDtos(d.getMedia()),
                    d.getStatus().name(),
                    d.getHelpfulCount(),
                    d.getPendingReportCount(),
                    reply != null,
                    helper.toReplyDto(reply, org),
                    d.getCreatedAt(),
                    d.getUpdatedAt()
            );
        }).toList();
    }
}
