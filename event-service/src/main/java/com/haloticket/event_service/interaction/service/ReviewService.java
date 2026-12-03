package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.interaction.config.InteractionMongoTx;
import com.haloticket.event_service.interaction.document.InteractionReactionDocument;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.document.ReviewRevisionDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.*;
import com.haloticket.event_service.interaction.repository.InteractionReactionRepository;
import com.haloticket.event_service.interaction.repository.ReviewReplyRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.interaction.repository.ReviewRevisionRepository;
import com.haloticket.event_service.interaction.service.ReviewEligibilityService.VerifiedEligibility;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.CheckedInTicketRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Nghiệp vụ Review phía Customer & Public API: tạo/sửa/xóa Review, đánh dấu hữu ích và truy vấn phân trang. */
@Service
@RequiredArgsConstructor
public class ReviewService {

    private final ReviewRepository reviewRepository;
    private final ReviewReplyRepository replyRepository;
    private final ReviewRevisionRepository revisionRepository;
    private final InteractionReactionRepository reactionRepository;
    private final EventOrganizerRepository organizerRepository;
    private final ReviewEligibilityService eligibilityService;
    private final RatingSummaryService ratingSummaryService;
    private final InteractionHelper helper;
    private final InteractionMediaService mediaService;
    private final InteractionRateLimiter rateLimiter;
    private final InteractionPublicCache cache;
    private final InteractionNotificationService notificationService;
    private final InteractionMongoTx interactionMongoTx;
    private final MongoTemplate mongoTemplate;
    private volatile Consumer<String> beforeUpdateReviewWriteHook;

    void setBeforeUpdateReviewWriteHook(Consumer<String> hook) {
        this.beforeUpdateReviewWriteHook = hook;
    }

    public MyReviewItem createReview(String eventId, String userId, CreateReviewRequest request) {
        rateLimiter.checkReviewCreate(userId);
        if (request == null || request.rating() == null || request.rating() < 1 || request.rating() > 5) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_RATING", "Số sao đánh giá phải từ 1 đến 5");
        }
        String content = InteractionHelper.normalizeOptionalContent(request.content());

        VerifiedEligibility verified = eligibilityService.verifyForUser(eventId, userId);
        if (!verified.response().eligible()) {
            String code = verified.response().reasonCode();
            HttpStatus status = switch (code) {
                case "REVIEW_ALREADY_EXISTS" -> HttpStatus.CONFLICT;
                case "UNAUTHENTICATED" -> HttpStatus.UNAUTHORIZED;
                default -> HttpStatus.FORBIDDEN;
            };
            throw new InteractionException(status, code);
        }

        ReviewDocument softDeleted = verified.softDeletedExisting();
        List<ReviewDocument.MediaItem> media = mediaService.validateAndPrepareReviewMedia(
                userId,
                softDeleted != null ? softDeleted.getId() : null,
                Set.of(),
                request.media()
        );

        CheckedInTicketRecord att = verified.attendance();
        Instant now = Instant.now();
        ReviewDocument.AttendanceReference ref = ReviewDocument.AttendanceReference.builder()
                .ticketId(att.ticketId())
                .showtimeId(att.showtimeId())
                .verifiedAt(att.checkedInAt() != null ? InteractionHelper.toInstant(att.checkedInAt()) : now)
                .build();

        ReviewDocument draft = verified.softDeletedExisting();
        if (draft != null) {
            draft.setOrganizerId(verified.organizerId());
            draft.setAttendanceReference(ref);
            draft.setRating(request.rating());
            draft.setContent(content);
            draft.setMedia(media);
            draft.setStatus(ReviewStatus.PUBLISHED);
            draft.setHiddenReason(null);
            draft.setDeletedAt(null);
            draft.setUpdatedAt(now);
            draft.setVersion(draft.getVersion() + 1);
        } else {
            draft = ReviewDocument.builder()
                    .userId(userId)
                    .eventId(eventId)
                    .organizerId(verified.organizerId())
                    .attendanceReference(ref)
                    .rating(request.rating())
                    .content(content)
                    .media(media)
                    .status(ReviewStatus.PUBLISHED)
                    .helpfulCount(0)
                    .replyCount(0)
                    .pendingReportCount(0)
                    .version(1L)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }

        draft.setRisk(InteractionRisk.queued(false));
        final ReviewDocument toSave = draft;
        Event event = helper.eventsById(List.of(eventId)).get(eventId);
        ReviewDocument doc;
        try {
            doc = interactionMongoTx.execute(() -> {
                ReviewDocument persisted;
                try {
                    persisted = reviewRepository.save(toSave);
                } catch (DuplicateKeyException dup) {
                    throw new InteractionException(HttpStatus.CONFLICT, "REVIEW_ALREADY_EXISTS", "Bạn đã đánh giá sự kiện này");
                }
                mediaService.markAttached(persisted.getId(), media);
                recordRevision(persisted, userId);
                notificationService.notifyReviewCreated(event, persisted);
                return persisted;
            });
        } catch (RuntimeException ex) {
            if (InteractionMongoTx.isWriteConflict(ex)) {
                throw new InteractionException(HttpStatus.CONFLICT, "REVIEW_ALREADY_EXISTS", "Bạn đã đánh giá sự kiện này");
            }
            throw ex;
        }

        ratingSummaryService.recomputeForReview(doc.getEventId(), doc.getOrganizerId());
        cache.evictEventAndOrganizer(doc.getEventId(), doc.getOrganizerId());
        return toMyReviewItem(doc);
    }

    public MyReviewItem updateReview(String reviewId, String userId, UpdateReviewRequest request) {
        ReviewDocument doc = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
        if (!userId.equals(doc.getUserId())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "REVIEW_ACCESS_DENIED");
        }
        if (doc.getStatus() == ReviewStatus.DELETED) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
        }
        if (request == null) {
            return toMyReviewItem(doc);
        }

        Integer oldRating = doc.getRating();
        Integer nextRating = oldRating;
        if (request.rating() != null) {
            if (request.rating() < 1 || request.rating() > 5) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_RATING", "Số sao đánh giá phải từ 1 đến 5");
            }
            nextRating = request.rating();
        }
        String nextContent = request.content() != null
                ? InteractionHelper.normalizeOptionalContent(request.content())
                : doc.getContent();
        Set<String> existingMediaKeys = doc.getMedia() == null
                ? Set.of()
                : doc.getMedia().stream().map(ReviewDocument.MediaItem::getObjectKey).filter(Objects::nonNull).collect(Collectors.toSet());
        List<ReviewDocument.MediaItem> nextMedia = request.media() != null
                ? mediaService.validateAndPrepareReviewMedia(userId, reviewId, existingMediaKeys, request.media())
                : doc.getMedia();

        Consumer<String> hook = this.beforeUpdateReviewWriteHook;
        if (hook != null) {
            hook.accept(reviewId);
        }

        // Cập nhật ở mức trường do tác giả sở hữu để không ghi đè status/hiddenReason từ kiểm duyệt đồng thời.
        Query query = Query.query(Criteria.where("_id").is(reviewId)
                .and("userId").is(userId)
                .and("status").ne(ReviewStatus.DELETED));
        Update update = new Update()
                .set("rating", nextRating)
                .inc("version", 1L)
                .set("updatedAt", Instant.now());
        if (request.content() != null) update.set("content", nextContent);
        if (request.media() != null) update.set("media", nextMedia);
        if (request.content() != null || request.media() != null) update.set("risk", InteractionRisk.queued(true));
        ReviewDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ReviewDocument.class);
        if (updated == null) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
        }

        if (request.media() != null) {
            mediaService.markAttached(updated.getId(), nextMedia);
        }
        recordRevision(updated, userId);
        if (!Objects.equals(oldRating, nextRating)) {
            ratingSummaryService.recomputeForReview(updated.getEventId(), updated.getOrganizerId());
        }
        cache.evictEventAndOrganizer(updated.getEventId(), updated.getOrganizerId());
        return toMyReviewItem(updated);
    }

    public void deleteReview(String reviewId, String userId) {
        ReviewDocument doc = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
        if (!userId.equals(doc.getUserId())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "REVIEW_ACCESS_DENIED");
        }
        if (doc.getStatus() == ReviewStatus.DELETED) {
            return;
        }
        Instant now = Instant.now();
        Query query = Query.query(Criteria.where("_id").is(reviewId)
                .and("userId").is(userId)
                .and("status").ne(ReviewStatus.DELETED));
        Update update = new Update()
                .set("status", ReviewStatus.DELETED)
                .set("deletedAt", now)
                .set("updatedAt", now);
        ReviewDocument previous = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(false), ReviewDocument.class);

        if (previous != null && previous.getStatus() == ReviewStatus.PUBLISHED) {
            ratingSummaryService.recomputeForReview(previous.getEventId(), previous.getOrganizerId());
        }
        if (previous != null) {
            cache.evictEventAndOrganizer(previous.getEventId(), previous.getOrganizerId());
        }
    }

    public HelpfulStatusResponse toggleHelpful(String reviewId, String userId, boolean helpful) {
        ReviewDocument doc = reviewRepository.findById(reviewId)
                .filter(r -> r.getStatus() == ReviewStatus.PUBLISHED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));

        if (helpful) {
            if (reactionRepository.findByTargetTypeAndTargetIdAndUserIdAndType(
                    ReactionTargetType.REVIEW, reviewId, userId, ReactionType.HELPFUL).isEmpty()) {
                Event event = helper.eventsById(List.of(doc.getEventId())).get(doc.getEventId());
                try {
                    interactionMongoTx.run(() -> {
                        InteractionReactionDocument saved = reactionRepository.save(InteractionReactionDocument.builder()
                                .targetType(ReactionTargetType.REVIEW)
                                .targetId(reviewId)
                                .userId(userId)
                                .type(ReactionType.HELPFUL)
                                .createdAt(Instant.now())
                                .build());
                        long updatedCount = reactionRepository.countByTargetTypeAndTargetIdAndType(
                                ReactionTargetType.REVIEW, reviewId, ReactionType.HELPFUL);
                        mongoTemplate.updateFirst(
                                Query.query(Criteria.where("_id").is(doc.getId())),
                                Update.update("helpfulCount", updatedCount),
                                ReviewDocument.class);
                        if (!userId.equals(doc.getUserId())) {
                            notificationService.notifyReviewHelpful(event, doc, saved, userId);
                        }
                    });
                } catch (DuplicateKeyException ignored) {
                    // Idempotent
                } catch (RuntimeException ex) {
                    if (!InteractionMongoTx.isWriteConflict(ex)) {
                        throw ex;
                    }
                }
            }
        } else {
            reactionRepository.findByTargetTypeAndTargetIdAndUserIdAndType(
                    ReactionTargetType.REVIEW, reviewId, userId, ReactionType.HELPFUL)
                    .ifPresent(existing -> {
                        reactionRepository.delete(existing);
                        long updatedCount = reactionRepository.countByTargetTypeAndTargetIdAndType(
                                ReactionTargetType.REVIEW, reviewId, ReactionType.HELPFUL);
                        mongoTemplate.updateFirst(
                                Query.query(Criteria.where("_id").is(doc.getId())),
                                Update.update("helpfulCount", updatedCount),
                                ReviewDocument.class);
                    });
        }

        long count = reactionRepository.countByTargetTypeAndTargetIdAndType(
                ReactionTargetType.REVIEW, reviewId, ReactionType.HELPFUL);
        cache.evictEventAndOrganizer(doc.getEventId(), doc.getOrganizerId());
        return new HelpfulStatusResponse(reviewId, count, helpful);
    }

    public PageResult<PublicReviewItem> listEventReviews(
            String eventId, Integer rating, Boolean hasMedia, String sortBy, int page, int pageSize, String viewerUserId) {
        return listEventReviews(eventId, rating, hasMedia, sortBy, page, pageSize, null, viewerUserId);
    }

    public PageResult<PublicReviewItem> listEventReviews(
            String eventId, Integer rating, Boolean hasMedia, String sortBy, int page, int pageSize,
            String focusId, String viewerUserId) {
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);
        boolean hasFocus = focusId != null && !focusId.isBlank();

        Supplier<PageResult<PublicReviewItem>> loader = () -> {
            List<Criteria> criteria = new ArrayList<>();
            criteria.add(Criteria.where("eventId").is(eventId));
            criteria.add(Criteria.where("status").is(ReviewStatus.PUBLISHED));
            if (rating != null && rating >= 1 && rating <= 5) {
                criteria.add(Criteria.where("rating").is(rating));
            }
            if (Boolean.TRUE.equals(hasMedia)) {
                criteria.add(Criteria.where("media.0").exists(true));
            }
            int effectivePage = safePage;
            if (hasFocus) {
                ReviewDocument focused = resolveFocusedReview(focusId.trim(), criteria);
                List<InteractionHelper.SortOrderValue> orders = "helpful".equalsIgnoreCase(sortBy)
                        ? List.of(
                                new InteractionHelper.SortOrderValue("helpfulCount", Sort.Direction.DESC, focused.getHelpfulCount()),
                                new InteractionHelper.SortOrderValue("createdAt", Sort.Direction.DESC, focused.getCreatedAt()))
                        : List.of(
                                new InteractionHelper.SortOrderValue("createdAt", Sort.Direction.DESC, focused.getCreatedAt()));
                long rank = InteractionHelper.countBefore(
                        mongoTemplate, criteria, orders, focused.getId(), ReviewDocument.class);
                effectivePage = (int) (rank / safeSize);
            }
            return queryPublicReviews(criteria, sortBy, effectivePage, safeSize, viewerUserId);
        };

        if (!hasFocus && (viewerUserId == null || viewerUserId.isBlank())) {
            String filterSig = "r=" + rating + "|m=" + hasMedia + "|s=" + sortBy + "|p=" + safePage + "|n=" + safeSize;
            return cache.getOrLoadEventReviews(eventId, filterSig, loader);
        }
        return loader.get();
    }

    public PageResult<PublicReviewItem> listOrganizerReviews(
            String idOrSlug, String eventId, Integer rating, Boolean hasMedia, String sortBy, int page, int pageSize, String viewerUserId) {
        EventOrganizer org = organizerRepository.findById(idOrSlug)
                .or(() -> organizerRepository.findBySlug(idOrSlug))
                .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));

        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        Supplier<PageResult<PublicReviewItem>> loader = () -> {
            List<Criteria> criteria = new ArrayList<>();
            criteria.add(Criteria.where("organizerId").is(org.getId()));
            criteria.add(Criteria.where("status").is(ReviewStatus.PUBLISHED));
            if (eventId != null && !eventId.isBlank()) {
                criteria.add(Criteria.where("eventId").is(eventId.trim()));
            }
            if (rating != null && rating >= 1 && rating <= 5) {
                criteria.add(Criteria.where("rating").is(rating));
            }
            if (Boolean.TRUE.equals(hasMedia)) {
                criteria.add(Criteria.where("media.0").exists(true));
            }
            return queryPublicReviews(criteria, sortBy, safePage, safeSize, viewerUserId);
        };

        if (viewerUserId == null || viewerUserId.isBlank()) {
            String filterSig = "e=" + eventId + "|r=" + rating + "|m=" + hasMedia + "|s=" + sortBy + "|p=" + safePage + "|n=" + safeSize;
            return cache.getOrLoadOrganizerReviews(org.getId(), filterSig, loader);
        }
        return loader.get();
    }

    public PageResult<MyReviewItem> listMyReviews(String userId, int page, int pageSize) {
        return listMyReviews(userId, page, pageSize, null);
    }

    public PageResult<MyReviewItem> listMyReviews(String userId, int page, int pageSize, String focusId) {
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);
        if (focusId != null && !focusId.isBlank()) {
            List<ReviewStatus> visibleStatuses = List.of(ReviewStatus.PUBLISHED, ReviewStatus.HIDDEN);
            ReviewDocument focused = reviewRepository.findById(focusId.trim())
                    .filter(r -> userId.equals(r.getUserId()) && visibleStatuses.contains(r.getStatus()))
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND"));
            List<Criteria> myCriteria = List.of(
                    Criteria.where("userId").is(userId),
                    Criteria.where("status").in(visibleStatuses)
            );
            long rank = InteractionHelper.countBefore(
                    mongoTemplate,
                    myCriteria,
                    List.of(new InteractionHelper.SortOrderValue("createdAt", Sort.Direction.DESC, focused.getCreatedAt())),
                    focused.getId(),
                    ReviewDocument.class);
            safePage = (int) (rank / safeSize);
        }
        Page<ReviewDocument> pageRes = reviewRepository.findByUserIdAndStatusInOrderByCreatedAtDescIdAsc(
                userId, List.of(ReviewStatus.PUBLISHED, ReviewStatus.HIDDEN), PageRequest.of(safePage, safeSize));
        List<ReviewDocument> docs = pageRes.getContent();
        if (docs.isEmpty()) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, pageRes.getTotalElements());
        }
        Map<String, Event> eventsMap = helper.eventsById(docs.stream().map(ReviewDocument::getEventId).collect(Collectors.toSet()));
        Map<String, EventOrganizer> orgsMap = helper.organizersById(
                docs.stream().map(ReviewDocument::getOrganizerId).filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<String, ReviewReplyDocument> repliesMap = repliesByReviewId(docs);

        List<MyReviewItem> items = docs.stream()
                .map(d -> toMyReviewItem(d, eventsMap.get(d.getEventId()), orgsMap.get(d.getOrganizerId()), repliesMap.get(d.getId())))
                .toList();
        return InteractionHelper.pageResult(items, safePage, safeSize, pageRes.getTotalElements());
    }

    private PageResult<PublicReviewItem> queryPublicReviews(
            List<Criteria> criteriaList, String sortBy, int page, int pageSize, String viewerUserId) {
        Criteria combined = new Criteria().andOperator(criteriaList.toArray(new Criteria[0]));
        Query countQuery = new Query(combined);
        long total = mongoTemplate.count(countQuery, ReviewDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), page, pageSize, 0);
        }

        Sort sort = "helpful".equalsIgnoreCase(sortBy)
                ? Sort.by(Sort.Order.desc("helpfulCount"), Sort.Order.desc("createdAt"), Sort.Order.asc("_id"))
                : Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("_id"));
        Query query = new Query(combined).with(PageRequest.of(page, pageSize, sort));
        List<ReviewDocument> docs = mongoTemplate.find(query, ReviewDocument.class);

        Set<String> eventIds = docs.stream().map(ReviewDocument::getEventId).collect(Collectors.toSet());
        Set<String> orgIds = docs.stream().map(ReviewDocument::getOrganizerId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> userIds = docs.stream().map(ReviewDocument::getUserId).collect(Collectors.toSet());
        List<String> reviewIds = docs.stream().map(ReviewDocument::getId).toList();

        Map<String, Event> eventsMap = helper.eventsById(eventIds);
        Map<String, EventOrganizer> orgsMap = helper.organizersById(orgIds);
        Map<String, InternalUserResponse> usersMap = helper.usersById(userIds);
        Map<String, ReviewReplyDocument> repliesMap = repliesByReviewId(docs);
        Set<String> helpfulIds = viewerUserId == null || viewerUserId.isBlank()
                ? Set.of()
                : reactionRepository.findByTargetTypeAndTargetIdInAndUserIdAndType(
                        ReactionTargetType.REVIEW, reviewIds, viewerUserId, ReactionType.HELPFUL)
                        .stream().map(InteractionReactionDocument::getTargetId).collect(Collectors.toSet());

        List<PublicReviewItem> items = docs.stream().map(d -> {
            Event ev = eventsMap.get(d.getEventId());
            EventOrganizer org = orgsMap.get(d.getOrganizerId());
            InternalUserResponse user = usersMap.get(d.getUserId());
            ReviewReplyDocument reply = repliesMap.get(d.getId());
            String thumb = ev != null ? (ev.getThumbnailUrl() != null ? ev.getThumbnailUrl() : ev.getBannerUrl()) : null;
            return new PublicReviewItem(
                    d.getId(),
                    d.getEventId(),
                    ev != null ? ev.getTitle() : null,
                    thumb,
                    d.getOrganizerId(),
                    InteractionHelper.displayOrganizerName(org),
                    InteractionHelper.displayUserName(user, "Khách hàng"),
                    user != null ? user.getAvatarUrl() : null,
                    d.getAttendanceReference() != null,
                    d.getRating(),
                    d.getContent(),
                    helper.toMediaDtos(d.getMedia()),
                    d.getStatus().name(),
                    d.getHelpfulCount(),
                    helpfulIds.contains(d.getId()),
                    helper.toReplyDto(reply, org),
                    d.getCreatedAt(),
                    d.getUpdatedAt()
            );
        }).toList();

        return InteractionHelper.pageResult(items, page, pageSize, total);
    }

    private Map<String, ReviewReplyDocument> repliesByReviewId(List<ReviewDocument> docs) {
        List<String> ids = docs.stream().map(ReviewDocument::getId).toList();
        if (ids.isEmpty()) return Map.of();
        return replyRepository.findByReviewIdInAndStatus(ids, ReplyStatus.PUBLISHED).stream()
                .collect(Collectors.toMap(ReviewReplyDocument::getReviewId, r -> r, (a, b) -> a));
    }

    private MyReviewItem toMyReviewItem(ReviewDocument doc) {
        Event ev = helper.eventsById(List.of(doc.getEventId())).get(doc.getEventId());
        EventOrganizer org = doc.getOrganizerId() == null
                ? null : helper.organizersById(List.of(doc.getOrganizerId())).get(doc.getOrganizerId());
        ReviewReplyDocument reply = replyRepository.findByReviewId(doc.getId())
                .filter(r -> r.getStatus() == ReplyStatus.PUBLISHED)
                .orElse(null);
        return toMyReviewItem(doc, ev, org, reply);
    }

    private MyReviewItem toMyReviewItem(ReviewDocument d, Event ev, EventOrganizer org, ReviewReplyDocument reply) {
        String thumb = ev != null ? (ev.getThumbnailUrl() != null ? ev.getThumbnailUrl() : ev.getBannerUrl()) : null;
        return new MyReviewItem(
                d.getId(),
                d.getEventId(),
                ev != null ? ev.getTitle() : null,
                thumb,
                d.getOrganizerId(),
                InteractionHelper.displayOrganizerName(org),
                org != null ? org.getSlug() : null,
                d.getAttendanceReference() != null,
                d.getAttendanceReference() != null ? d.getAttendanceReference().getVerifiedAt() : null,
                d.getRating(),
                d.getContent(),
                helper.toMediaDtos(d.getMedia()),
                d.getStatus().name(),
                d.getStatus() == ReviewStatus.HIDDEN ? d.getHiddenReason() : null,
                d.getHelpfulCount(),
                helper.toReplyDto(reply, org),
                d.getCreatedAt(),
                d.getUpdatedAt()
        );
    }

    private ReviewDocument resolveFocusedReview(String focusId, List<Criteria> baseCriteria) {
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
        return review;
    }

    private void recordRevision(ReviewDocument doc, String editedBy) {
        revisionRepository.save(ReviewRevisionDocument.builder()
                .reviewId(doc.getId())
                .version(doc.getVersion())
                .rating(doc.getRating())
                .content(doc.getContent())
                .media(doc.getMedia())
                .editedBy(editedBy)
                .createdAt(Instant.now())
                .build());
    }
}
