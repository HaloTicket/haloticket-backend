package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.interaction.config.InteractionMongoTx;
import com.haloticket.event_service.interaction.document.*;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.*;
import com.haloticket.event_service.interaction.repository.*;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Nghiệp vụ báo cáo vi phạm, hàng chờ kiểm duyệt Admin, ẩn/khôi phục nội dung và nhật ký audit. */
@Service
@RequiredArgsConstructor
public class ReportAndModerationService {

    private final InteractionReportRepository reportRepository;
    private final ReviewRepository reviewRepository;
    private final ReviewReplyRepository replyRepository;
    private final CommentRepository commentRepository;
    private final ModerationLogRepository moderationLogRepository;
    private final ReviewRevisionRepository reviewRevisionRepository;
    private final RatingSummaryService ratingSummaryService;
    private final EventAccessService eventAccessService;
    private final InteractionHelper helper;
    private final InteractionRateLimiter rateLimiter;
    private final InteractionPublicCache cache;
    private final InteractionNotificationService notificationService;
    private final InteractionMongoTx interactionMongoTx;
    private final MongoTemplate mongoTemplate;
    private final BlogPostRepository blogPostRepository;
    private final BlogRevisionRepository blogRevisionRepository;

    public ReportItem createReport(String reporterId, CreateReportRequest request) {
        rateLimiter.checkReportCreate(reporterId);
        if (request == null || request.targetType() == null || request.targetId() == null || request.targetId().isBlank()) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET");
        }
        ReportTargetType targetType = parseTargetType(request.targetType());
        ReportReason reason = parseReason(request.reason());
        String description = InteractionHelper.normalizeOptionalContent(request.description());
        String targetId = request.targetId().trim();

        TargetSnapshot snapshot = loadTargetSnapshot(targetType, targetId);
        if ("DELETED".equals(snapshot.status())) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Nội dung đã bị xóa");
        }

        if (reportRepository.findFirstByTargetTypeAndTargetIdAndReporterIdAndStatusAndTargetVersion(
                targetType, targetId, reporterId, ReportStatus.PENDING, snapshot.version()).isPresent()) {
            throw new InteractionException(HttpStatus.CONFLICT, "REPORT_ALREADY_EXISTS",
                    "Bạn đã báo cáo nội dung này và đang chờ xử lý");
        }

        TargetContext targetCtx = loadTargetContext(targetType, targetId);
        Instant now = Instant.now();
        InteractionReportDocument draft = InteractionReportDocument.builder()
                .targetType(targetType)
                .targetId(targetId)
                .targetVersion(snapshot.version())
                .reporterId(reporterId)
                .reason(reason)
                .description(description)
                .status(ReportStatus.PENDING)
                .createdAt(now)
                .updatedAt(now)
                .build();
        InteractionReportDocument report = interactionMongoTx.execute(() -> {
            InteractionReportDocument persisted = reportRepository.save(draft);
            syncPendingReportCount(targetType, targetId);
            notificationService.notifyReportCreated(
                    persisted, targetCtx.event(), targetCtx.post(), targetCtx.review(), targetCtx.comment());
            return persisted;
        });
        return toReportItem(report, snapshot, Map.of(), 1L);
    }

    public AdminInteractionSummaryDto getAdminSummary() {
        eventAccessService.requirePlatformAdmin();
        long totalReviews = reviewRepository.count();
        long publishedReviews = reviewRepository.countByStatus(ReviewStatus.PUBLISHED);
        long reportedReviews = reviewRepository.countByStatusInAndPendingReportCountGreaterThan(
                List.of(ReviewStatus.PUBLISHED, ReviewStatus.HIDDEN), 0);
        long hiddenReviews = reviewRepository.countByStatus(ReviewStatus.HIDDEN);

        long totalComments = commentRepository.count();
        long publishedComments = commentRepository.countByStatus(CommentStatus.PUBLISHED);
        long reportedComments = commentRepository.countByStatusInAndPendingReportCountGreaterThan(
                List.of(CommentStatus.PUBLISHED, CommentStatus.HIDDEN), 0);
        long hiddenComments = commentRepository.countByStatus(CommentStatus.HIDDEN);
        long pendingReports = reportRepository.countByStatus(ReportStatus.PENDING);

        return new AdminInteractionSummaryDto(
                totalReviews, publishedReviews, reportedReviews, hiddenReviews,
                totalComments, publishedComments, reportedComments, hiddenComments,
                pendingReports
        );
    }

    public PageResult<AdminReviewItem> listAdminReviews(
            String keyword, String organizerId, String eventId, Integer rating, String status,
            Boolean reportedOnly, LocalDate dateFrom, LocalDate dateTo,
            String sortBy, String sortDirection, int page, int pageSize) {
        eventAccessService.requirePlatformAdmin();
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        List<Criteria> criteria = new ArrayList<>();
        if (organizerId != null && !organizerId.isBlank()) criteria.add(Criteria.where("organizerId").is(organizerId.trim()));
        if (eventId != null && !eventId.isBlank()) criteria.add(Criteria.where("eventId").is(eventId.trim()));
        if (rating != null && rating >= 1 && rating <= 5) criteria.add(Criteria.where("rating").is(rating));
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            criteria.add(Criteria.where("status").is(ReviewStatus.valueOf(status.trim().toUpperCase(Locale.ROOT))));
        }
        if (Boolean.TRUE.equals(reportedOnly)) {
            criteria.add(Criteria.where("pendingReportCount").gt(0));
        }
        if (keyword != null && !keyword.isBlank()) {
            criteria.add(Criteria.where("content").regex(Pattern.quote(keyword.trim()), "i"));
        }
        InteractionHelper.appendDateRange(criteria, dateFrom, dateTo);

        Query query = criteria.isEmpty() ? new Query() : new Query(new Criteria().andOperator(criteria.toArray(new Criteria[0])));
        long total = mongoTemplate.count(query, ReviewDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }
        String sortField = "rating".equals(sortBy) ? "rating" : "createdAt";
        List<ReviewDocument> docs = mongoTemplate.find(
                query.with(PageRequest.of(safePage, safeSize, adminSort(sortField, sortDirection))),
                ReviewDocument.class);

        Map<String, Event> eventsMap = helper.eventsById(docs.stream().map(ReviewDocument::getEventId).collect(Collectors.toSet()));
        Map<String, EventOrganizer> orgsMap = helper.organizersById(
                docs.stream().map(ReviewDocument::getOrganizerId).filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<String, InternalUserResponse> usersMap = helper.usersById(docs.stream().map(ReviewDocument::getUserId).collect(Collectors.toSet()));

        List<AdminReviewItem> items = docs.stream().map(d -> {
            Event ev = eventsMap.get(d.getEventId());
            EventOrganizer org = d.getOrganizerId() == null ? null : orgsMap.get(d.getOrganizerId());
            InternalUserResponse user = usersMap.get(d.getUserId());
            return new AdminReviewItem(
                    d.getId(), d.getEventId(), ev != null ? ev.getTitle() : null,
                    d.getOrganizerId(), InteractionHelper.displayOrganizerName(org),
                    d.getUserId(), InteractionHelper.displayUserName(user, "Khách hàng"),
                    d.getRating(), d.getContent(), helper.toMediaDtos(d.getMedia()),
                    d.getStatus().name(), d.getPendingReportCount(), d.getHelpfulCount(),
                    d.getReplyCount() > 0, d.getCreatedAt(), d.getUpdatedAt()
            );
        }).toList();
        return InteractionHelper.pageResult(items, safePage, safeSize, total);
    }

    @Transactional(readOnly = true)
    public PageResult<AdminCommentItem> listAdminComments(
            String keyword, String targetType, String status, Boolean reportedOnly, LocalDate dateFrom,
            LocalDate dateTo, String sortDirection, int page, int pageSize) {
        eventAccessService.requirePlatformAdmin();
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        List<Criteria> criteria = new ArrayList<>();
        if (targetType != null && !targetType.isBlank() && !"ALL".equalsIgnoreCase(targetType)) {
            criteria.add(Criteria.where("targetType").is(CommentTargetType.valueOf(targetType.trim().toUpperCase(Locale.ROOT))));
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            criteria.add(Criteria.where("status").is(CommentStatus.valueOf(status.trim().toUpperCase(Locale.ROOT))));
        }
        if (Boolean.TRUE.equals(reportedOnly)) {
            criteria.add(Criteria.where("pendingReportCount").gt(0));
        }
        if (keyword != null && !keyword.isBlank()) {
            criteria.add(Criteria.where("content").regex(Pattern.quote(keyword.trim()), "i"));
        }
        InteractionHelper.appendDateRange(criteria, dateFrom, dateTo);

        Query query = criteria.isEmpty() ? new Query() : new Query(new Criteria().andOperator(criteria.toArray(new Criteria[0])));
        long total = mongoTemplate.count(query, CommentDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }
        List<CommentDocument> docs = mongoTemplate.find(
                query.with(PageRequest.of(safePage, safeSize, adminSort("createdAt", sortDirection))),
                CommentDocument.class);

        Set<String> eventIds = docs.stream()
                .filter(c -> c.getTargetType() == CommentTargetType.EVENT)
                .map(CommentDocument::getTargetId).collect(Collectors.toSet());
        Map<String, Event> eventsMap = helper.eventsById(eventIds);
        Set<String> blogIds = docs.stream().filter(c -> c.getTargetType() == CommentTargetType.BLOG_POST)
                .map(CommentDocument::getTargetId).collect(Collectors.toSet());
        Map<String, BlogPost> posts = blogPostRepository.findAllById(blogIds).stream()
                .collect(Collectors.toMap(BlogPost::getId, post -> post));
        Set<String> revisionIds = posts.values().stream().map(ReportAndModerationService::displayRevision)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<String, BlogRevision> revisions = blogRevisionRepository.findAllById(revisionIds).stream()
                .collect(Collectors.toMap(BlogRevision::getId, revision -> revision));
        Set<String> organizerIds = new HashSet<>();
        Set<String> userIds = docs.stream().map(CommentDocument::getAuthorId).filter(Objects::nonNull).collect(Collectors.toSet());
        eventsMap.values().forEach(event -> {
            organizerIds.add(event.getPrimaryOrganizerId());
            userIds.add(event.getCreatedBy());
        });
        posts.values().forEach(post -> {
            organizerIds.add(post.getOrganizerProfileId());
            userIds.add(post.getAuthorId());
        });
        organizerIds.remove(null);
        userIds.remove(null);
        Map<String, EventOrganizer> organizers = helper.organizersById(organizerIds);
        Map<String, InternalUserResponse> usersMap = helper.usersById(userIds);

        List<AdminCommentItem> items = docs.stream().map(d -> {
            Event event = d.getTargetType() == CommentTargetType.EVENT ? eventsMap.get(d.getTargetId()) : null;
            BlogPost post = d.getTargetType() == CommentTargetType.BLOG_POST ? posts.get(d.getTargetId()) : null;
            BlogRevision revision = post == null ? null : revisions.get(displayRevision(post));
            String targetTitle = event != null ? event.getTitle() : revision != null ? revision.getTitle() : null;
            String targetSlug = post != null && post.getStatus() == PostStatus.PUBLISHED && post.getDeletedAt() == null
                    ? post.getSlug() : null;
            String organizerId = event != null ? event.getPrimaryOrganizerId() : post == null ? null : post.getOrganizerProfileId();
            EventOrganizer organizer = organizerId == null ? null : organizers.get(organizerId);
            if (organizer == null && event != null && organizerId == null
                    && event.getOrganizers() != null && event.getOrganizers().size() == 1) {
                organizer = event.getOrganizers().getFirst();
            }
            String authorId = event != null ? event.getCreatedBy() : post == null ? null : post.getAuthorId();
            String targetAuthorName = InteractionHelper.displayUserName(authorId == null ? null : usersMap.get(authorId), null);
            InternalUserResponse user = d.getAuthorId() == null ? null : usersMap.get(d.getAuthorId());
            return new AdminCommentItem(
                    d.getId(), d.getTargetType().name(), d.getTargetId(), targetTitle,
                    targetSlug, organizer == null ? null : organizer.getName(), targetAuthorName,
                    d.getAuthorId(), InteractionHelper.displayUserName(user, "Người dùng"),
                    d.getAuthorType().name(), d.getContent(), d.getStatus().name(),
                    d.getPendingReportCount(), d.getReplyCount(), d.getCreatedAt(), d.getUpdatedAt()
            );
        }).toList();
        return InteractionHelper.pageResult(items, safePage, safeSize, total);
    }

    private static String displayRevision(BlogPost post) {
        return post.getPublishedRevisionId() == null ? post.getLatestRevisionId() : post.getPublishedRevisionId();
    }

    public PageResult<ReportItem> listAdminReports(
            String status, String targetType, String keyword, LocalDate dateFrom, LocalDate dateTo,
            boolean grouped, String sortDirection, int page, int pageSize) {
        eventAccessService.requirePlatformAdmin();
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        List<Criteria> criteria = new ArrayList<>();
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            criteria.add(Criteria.where("status").is(ReportStatus.valueOf(status.trim().toUpperCase(Locale.ROOT))));
        }
        if (targetType != null && !targetType.isBlank() && !"ALL".equalsIgnoreCase(targetType)) {
            criteria.add(Criteria.where("targetType").is(parseTargetType(targetType)));
        }
        InteractionHelper.appendDateRange(criteria, dateFrom, dateTo);
        String term = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);

        Query query = criteria.isEmpty() ? new Query() : new Query(new Criteria().andOperator(criteria.toArray(new Criteria[0])));

        if (!grouped && term.isEmpty()) {
            long total = mongoTemplate.count(query, InteractionReportDocument.class);
            if (total == 0) {
                return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
            }
            List<InteractionReportDocument> docs = mongoTemplate.find(
                    query.with(PageRequest.of(safePage, safeSize, adminSort("createdAt", sortDirection))),
                    InteractionReportDocument.class);
            return InteractionHelper.pageResult(mapReportItems(docs), safePage, safeSize, total);
        }

        // Nhóm các báo cáo trùng targetType + targetId để Admin không xử lý lặp lại
        boolean ascending = "ASC".equalsIgnoreCase(sortDirection);
        List<InteractionReportDocument> all = mongoTemplate.find(
                query.with(adminSort("createdAt", !grouped && ascending ? "ASC" : "DESC")), InteractionReportDocument.class);
        if (!term.isEmpty()) {
            // ponytail: resolve search candidates on demand. Add an indexed projection if report volume warrants it.
            Map<String, ReportItem> matches = mapReportItems(all).stream()
                    .filter(item -> containsReportTerm(item.targetSnippet(), term)
                            || containsReportTerm(item.reporterName(), term) || containsReportTerm(item.description(), term))
                    .collect(Collectors.toMap(ReportItem::id, item -> item));
            all = all.stream().filter(report -> matches.containsKey(report.getId())).toList();
            if (!grouped) {
                List<ReportItem> items = all.stream().skip((long) safePage * safeSize).limit(safeSize)
                        .map(report -> matches.get(report.getId())).toList();
                return InteractionHelper.pageResult(items, safePage, safeSize, all.size());
            }
        }
        Map<String, List<InteractionReportDocument>> groups = new LinkedHashMap<>();
        for (InteractionReportDocument r : all) {
            groups.computeIfAbsent(r.getTargetType().name() + ":" + r.getTargetId(), k -> new ArrayList<>()).add(r);
        }
        List<Map.Entry<String, List<InteractionReportDocument>>> list = new ArrayList<>(groups.entrySet());
        groups.values().forEach(group -> group.stream().filter(r -> r.getStatus() == ReportStatus.PENDING)
                .findFirst().filter(r -> r != group.getFirst()).ifPresent(pending -> {
                    group.remove(pending);
                    group.addFirst(pending);
                }));
        Comparator<InteractionReportDocument> byDate = Comparator
                .comparing(InteractionReportDocument::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()));
        if (!ascending) byDate = byDate.reversed();
        list.sort(Comparator.comparing(entry -> entry.getValue().getFirst(), byDate.thenComparing(InteractionReportDocument::getId)));
        long total = list.size();
        int from = safePage * safeSize;
        if (from >= list.size()) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, total);
        }
        List<Map.Entry<String, List<InteractionReportDocument>>> slice = list.subList(from, Math.min(from + safeSize, list.size()));
        List<InteractionReportDocument> representatives = slice.stream().map(e -> e.getValue().get(0)).toList();
        Map<String, Long> groupPendingCounts = slice.stream().collect(Collectors.toMap(
                e -> e.getValue().get(0).getId(),
                e -> e.getValue().stream().filter(r -> r.getStatus() == ReportStatus.PENDING).count()
        ));
        return InteractionHelper.pageResult(mapReportItems(representatives, groupPendingCounts), safePage, safeSize, total);
    }

    private static boolean containsReportTerm(String text, String term) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(term);
    }

    public AdminInteractionDetail getAdminInteractionDetail(String rawType, String id) {
        eventAccessService.requirePlatformAdmin();
        ReportTargetType type = parseTargetType(rawType);
        List<ReportItem> reports = mapReportItems(reportRepository.findByTargetTypeAndTargetIdOrderByCreatedAtDescIdAsc(type, id));
        List<ModerationLogItem> logs = listAuditLogs(rawType, id);

        if (type == ReportTargetType.REVIEW) {
            ReviewDocument doc = reviewRepository.findById(id)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND"));
            Event ev = helper.eventsById(List.of(doc.getEventId())).get(doc.getEventId());
            EventOrganizer org = doc.getOrganizerId() == null ? null : helper.organizersById(List.of(doc.getOrganizerId())).get(doc.getOrganizerId());
            InternalUserResponse user = helper.usersById(List.of(doc.getUserId())).get(doc.getUserId());
            ReviewReplyDocument reply = replyRepository.findByReviewId(id).orElse(null);
            List<ReviewRevisionItem> revisions = reviewRevisionRepository.findByReviewIdOrderByVersionDesc(id).stream()
                    .map(rev -> new ReviewRevisionItem(rev.getId(), rev.getVersion(), rev.getRating(), rev.getContent(),
                            helper.toMediaDtos(rev.getMedia()), rev.getEditedBy(), rev.getCreatedAt()))
                    .toList();

            return new AdminInteractionDetail(
                    type.name(), doc.getId(), doc.getStatus().name(), doc.getHiddenReason(),
                    doc.getContent(), doc.getRating(), doc.getUserId(), InteractionHelper.displayUserName(user, "Khách hàng"),
                    doc.getEventId(), ev != null ? ev.getTitle() : null,
                    doc.getOrganizerId(), InteractionHelper.displayOrganizerName(org),
                    doc.getAttendanceReference() != null,
                    helper.toMediaDtos(doc.getMedia()),
                    helper.toReplyDto(reply, org),
                    reports, revisions, logs, doc.getCreatedAt(), doc.getUpdatedAt()
            );
        }

        if (type == ReportTargetType.REVIEW_REPLY) {
            ReviewReplyDocument reply = replyRepository.findById(id)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REPLY_NOT_FOUND"));
            ReviewDocument review = reviewRepository.findById(reply.getReviewId()).orElse(null);
            EventOrganizer org = reply.getOrganizerId() == null ? null : helper.organizersById(List.of(reply.getOrganizerId())).get(reply.getOrganizerId());
            return new AdminInteractionDetail(
                    type.name(), reply.getId(), reply.getStatus().name(), reply.getHiddenReason(),
                    reply.getContent(), null, reply.getAuthorId(), InteractionHelper.displayOrganizerName(org),
                    review != null ? review.getEventId() : null, null,
                    reply.getOrganizerId(), InteractionHelper.displayOrganizerName(org),
                    false, List.of(), null, reports, List.of(), logs, reply.getCreatedAt(), reply.getUpdatedAt()
            );
        }

        CommentDocument comment = commentRepository.findById(id)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND"));
        InternalUserResponse user = helper.usersById(List.of(comment.getAuthorId())).get(comment.getAuthorId());
        EventOrganizer org = comment.getOrganizerId() == null ? null : helper.organizersById(List.of(comment.getOrganizerId())).get(comment.getOrganizerId());
        String eventId = comment.getTargetType() == CommentTargetType.EVENT ? comment.getTargetId() : null;
        Event ev = eventId == null ? null : helper.eventsById(List.of(eventId)).get(eventId);
        return new AdminInteractionDetail(
                type.name(), comment.getId(), comment.getStatus().name(), comment.getHiddenReason(),
                comment.getContent(), null, comment.getAuthorId(), InteractionHelper.displayUserName(user, "Người dùng"),
                eventId, ev != null ? ev.getTitle() : null,
                comment.getOrganizerId(), org != null ? InteractionHelper.displayOrganizerName(org) : null,
                false, List.of(), null, reports, List.of(), logs, comment.getCreatedAt(), comment.getUpdatedAt()
        );
    }

    public AdminInteractionDetail hideInteraction(String rawType, String id, String adminId, String rawReason) {
        eventAccessService.requirePlatformAdmin();
        String reason = InteractionHelper.requireContent(rawReason);
        ReportTargetType type = parseTargetType(rawType);
        VisibilitySideEffects sideEffects = interactionMongoTx.execute(() -> applyVisibilityChange(type, id, adminId, true, reason));
        applySideEffectsAfterCommit(sideEffects);
        return getAdminInteractionDetail(rawType, id);
    }

    public AdminInteractionDetail restoreInteraction(String rawType, String id, String adminId, String rawReason) {
        eventAccessService.requirePlatformAdmin();
        String reason = InteractionHelper.requireContent(rawReason);
        ReportTargetType type = parseTargetType(rawType);
        VisibilitySideEffects sideEffects = interactionMongoTx.execute(() -> applyVisibilityChange(type, id, adminId, false, reason));
        applySideEffectsAfterCommit(sideEffects);
        return getAdminInteractionDetail(rawType, id);
    }

    public ReportItem resolveReport(String reportId, String adminId, ResolveReportRequest request) {
        eventAccessService.requirePlatformAdmin();
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "MODERATION_ACTION_REQUIRED");
        }
        String note = InteractionHelper.requireContent(request.note());
        ReportResolutionAction action;
        try {
            action = ReportResolutionAction.valueOf(request.action().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_MODERATION_ACTION");
        }

        InteractionReportDocument report = reportRepository.findById(reportId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "REPORT_NOT_FOUND"));

        ReportStatus targetReportStatus = action == ReportResolutionAction.HIDE_CONTENT
                ? ReportStatus.RESOLVED : ReportStatus.DISMISSED;
        Instant now = Instant.now();
        InteractionReportDocument.Resolution resolution = InteractionReportDocument.Resolution.builder()
                .resolvedBy(adminId)
                .resolvedAt(now)
                .action(action)
                .note(note)
                .build();

        boolean resolveAll = request.resolveAllForTarget() == null || Boolean.TRUE.equals(request.resolveAllForTarget());
        List<InteractionReportDocument> initialToUpdate = resolveAll
                ? reportRepository.findByTargetTypeAndTargetIdAndStatus(report.getTargetType(), report.getTargetId(), ReportStatus.PENDING)
                : List.of(report);
        final List<InteractionReportDocument> toUpdate = initialToUpdate.isEmpty() ? List.of(report) : initialToUpdate;
        TargetContext targetCtx = loadTargetContext(report.getTargetType(), report.getTargetId());

        VisibilitySideEffects sideEffects = interactionMongoTx.execute(() -> {
            for (InteractionReportDocument r : toUpdate) {
                r.setStatus(targetReportStatus);
                r.setResolution(resolution);
                r.setUpdatedAt(now);
                reportRepository.save(r);
            }

            VisibilitySideEffects fx = null;
            if (action == ReportResolutionAction.HIDE_CONTENT) {
                fx = applyVisibilityChange(report.getTargetType(), report.getTargetId(), adminId, true, note);
            } else {
                moderationLogRepository.save(ModerationLogDocument.builder()
                        .targetType(report.getTargetType())
                        .targetId(report.getTargetId())
                        .actorId(adminId)
                        .action(ModerationAction.REPORT_DISMISS)
                        .previousStatus(ReportStatus.PENDING.name())
                        .newStatus(ReportStatus.DISMISSED.name())
                        .reason(note)
                        .createdAt(now)
                        .build());
            }

            syncPendingReportCount(report.getTargetType(), report.getTargetId());
            notificationService.notifyReportResolved(
                    toUpdate, action.name(), note, adminId,
                    targetCtx.event(), targetCtx.post(), targetCtx.review(), targetCtx.comment());
            return fx;
        });

        applySideEffectsAfterCommit(sideEffects);
        InteractionReportDocument refreshed = reportRepository.findById(reportId).orElse(report);
        TargetSnapshot snapshot = loadTargetSnapshot(refreshed.getTargetType(), refreshed.getTargetId());
        return toReportItem(refreshed, snapshot, helper.usersById(List.of(refreshed.getReporterId())), 0L);
    }

    public List<ModerationLogItem> listAuditLogs(String rawType, String id) {
        eventAccessService.requirePlatformAdmin();
        ReportTargetType type = parseTargetType(rawType);
        return moderationLogRepository.findByTargetTypeAndTargetIdOrderByCreatedAtDescIdAsc(type, id).stream()
                .map(l -> new ModerationLogItem(
                        l.getId(), l.getTargetType().name(), l.getTargetId(), l.getActorId(),
                        l.getAction().name(), l.getPreviousStatus(), l.getNewStatus(), l.getReason(), l.getCreatedAt()
                ))
                .toList();
    }

    private record VisibilitySideEffects(boolean recomputeSummary, String eventId, String organizerId) {}

    private record TargetContext(Event event, BlogPost post, BlogRevision revision,
                                 ReviewDocument review, CommentDocument comment) {}

    private void applySideEffectsAfterCommit(VisibilitySideEffects sideEffects) {
        if (sideEffects == null) return;
        if (sideEffects.recomputeSummary()) {
            ratingSummaryService.recomputeForReview(sideEffects.eventId(), sideEffects.organizerId());
        }
        if (sideEffects.eventId() != null || sideEffects.organizerId() != null) {
            cache.evictEventAndOrganizer(sideEffects.eventId(), sideEffects.organizerId());
        }
    }

    private TargetContext loadTargetContext(ReportTargetType type, String id) {
        if (type == ReportTargetType.REVIEW) {
            ReviewDocument review = reviewRepository.findById(id).orElse(null);
            Event ev = review != null && review.getEventId() != null
                    ? helper.eventsById(List.of(review.getEventId())).get(review.getEventId()) : null;
            return new TargetContext(ev, null, null, review, null);
        }
        if (type == ReportTargetType.REVIEW_REPLY) {
            ReviewReplyDocument reply = replyRepository.findById(id).orElse(null);
            ReviewDocument review = reply != null && reply.getReviewId() != null
                    ? reviewRepository.findById(reply.getReviewId()).orElse(null) : null;
            Event ev = review != null && review.getEventId() != null
                    ? helper.eventsById(List.of(review.getEventId())).get(review.getEventId()) : null;
            return new TargetContext(ev, null, null, review, null);
        }
        CommentDocument comment = commentRepository.findById(id).orElse(null);
        if (comment == null) {
            return new TargetContext(null, null, null, null, null);
        }
        if (comment.getTargetType() == CommentTargetType.EVENT) {
            Event ev = comment.getTargetId() != null
                    ? helper.eventsById(List.of(comment.getTargetId())).get(comment.getTargetId()) : null;
            return new TargetContext(ev, null, null, null, comment);
        }
        BlogPost post = comment.getTargetId() != null ? blogPostRepository.findById(comment.getTargetId()).orElse(null) : null;
        BlogRevision rev = post != null && displayRevision(post) != null
                ? blogRevisionRepository.findById(displayRevision(post)).orElse(null) : null;
        return new TargetContext(null, post, rev, null, comment);
    }

    private VisibilitySideEffects applyVisibilityChange(
            ReportTargetType type, String id, String adminId, boolean hide, String reason) {
        Instant now = Instant.now();
        if (type == ReportTargetType.REVIEW) {
            ReviewStatus next = hide ? ReviewStatus.HIDDEN : ReviewStatus.PUBLISHED;
            ReviewDocument previous = mongoTemplate.findAndModify(
                    Query.query(Criteria.where("_id").is(id).and("status").ne(ReviewStatus.DELETED)),
                    new Update()
                            .set("status", next)
                            .set("hiddenReason", hide ? reason : null)
                            .set("updatedAt", now),
                    FindAndModifyOptions.options().returnNew(false),
                    ReviewDocument.class);
            if (previous == null) {
                if (reviewRepository.existsById(id)) {
                    throw new InteractionException(HttpStatus.CONFLICT, "REVIEW_DELETED");
                }
                throw new InteractionException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
            }
            ModerationLogDocument savedLog = writeModerationLog(
                    type, id, adminId, hide ? ModerationAction.HIDE : ModerationAction.RESTORE,
                    previous.getStatus().name(), next.name(), reason, now);
            if (previous.getStatus() != next) {
                Event ev = helper.eventsById(List.of(previous.getEventId())).get(previous.getEventId());
                notificationService.notifyReviewVisibilityChanged(
                        ev, previous, hide, savedLog.getId(), reason, adminId);
            }
            return new VisibilitySideEffects(true, previous.getEventId(), previous.getOrganizerId());
        }

        if (type == ReportTargetType.REVIEW_REPLY) {
            ReplyStatus next = hide ? ReplyStatus.HIDDEN : ReplyStatus.PUBLISHED;
            ReviewReplyDocument previous = mongoTemplate.findAndModify(
                    Query.query(Criteria.where("_id").is(id).and("status").ne(ReplyStatus.DELETED)),
                    new Update()
                            .set("status", next)
                            .set("hiddenReason", hide ? reason : null)
                            .set("updatedAt", now),
                    FindAndModifyOptions.options().returnNew(false),
                    ReviewReplyDocument.class);
            if (previous == null) {
                if (replyRepository.existsById(id)) {
                    throw new InteractionException(HttpStatus.CONFLICT, "REPLY_DELETED");
                }
                throw new InteractionException(HttpStatus.NOT_FOUND, "REPLY_NOT_FOUND");
            }
            ReviewDocument review = reviewRepository.findById(previous.getReviewId()).orElse(null);
            if (review != null) {
                mongoTemplate.updateFirst(
                        Query.query(Criteria.where("_id").is(review.getId())),
                        Update.update("replyCount", hide ? 0L : 1L),
                        ReviewDocument.class);
            }
            ModerationLogDocument savedLog = writeModerationLog(
                    type, id, adminId, hide ? ModerationAction.HIDE : ModerationAction.RESTORE,
                    previous.getStatus().name(), next.name(), reason, now);
            if (previous.getStatus() != next && review != null) {
                Event ev = helper.eventsById(List.of(review.getEventId())).get(review.getEventId());
                notificationService.notifyReviewReplyVisibilityChanged(
                        ev, review, previous, hide, savedLog.getId(), reason, adminId);
            }
            return review != null
                    ? new VisibilitySideEffects(false, review.getEventId(), review.getOrganizerId())
                    : new VisibilitySideEffects(false, null, null);
        }

        CommentStatus next = hide ? CommentStatus.HIDDEN : CommentStatus.PUBLISHED;
        CommentDocument previous = mongoTemplate.findAndModify(
                Query.query(Criteria.where("_id").is(id).and("status").ne(CommentStatus.DELETED)),
                new Update()
                        .set("status", next)
                        .set("hiddenReason", hide ? reason : null)
                        .set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(false),
                CommentDocument.class);
        if (previous == null) {
            if (commentRepository.existsById(id)) {
                throw new InteractionException(HttpStatus.CONFLICT, "COMMENT_DELETED");
            }
            throw new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND");
        }
        ModerationLogDocument savedLog = writeModerationLog(
                type, id, adminId, hide ? ModerationAction.HIDE : ModerationAction.RESTORE,
                previous.getStatus().name(), next.name(), reason, now);
        if (previous.getStatus() != next) {
            if (previous.getParentId() != null && !previous.getParentId().isBlank()) {
                commentRepository.findById(previous.getParentId()).ifPresent(parent -> {
                    parent.setReplyCount(Math.max(0L, parent.getReplyCount() + (hide ? -1L : 1L)));
                    commentRepository.save(parent);
                });
            }
            Event ev = previous.getTargetType() == CommentTargetType.EVENT
                    ? helper.eventsById(List.of(previous.getTargetId())).get(previous.getTargetId()) : null;
            BlogPost post = previous.getTargetType() == CommentTargetType.BLOG_POST
                    ? blogPostRepository.findById(previous.getTargetId()).orElse(null) : null;
            BlogRevision rev = post != null && displayRevision(post) != null
                    ? blogRevisionRepository.findById(displayRevision(post)).orElse(null) : null;
            notificationService.notifyCommentVisibilityChanged(
                    previous, ev, post, rev, hide, savedLog.getId(), reason, adminId);
        }
        return new VisibilitySideEffects(false, null, null);
    }

    private ModerationLogDocument writeModerationLog(
            ReportTargetType type, String id, String actorId, ModerationAction action,
            String prevStatus, String newStatus, String reason, Instant now) {
        return moderationLogRepository.save(ModerationLogDocument.builder()
                .targetType(type)
                .targetId(id)
                .actorId(actorId)
                .action(action)
                .previousStatus(prevStatus)
                .newStatus(newStatus)
                .reason(reason)
                .createdAt(now)
                .build());
    }

    private void syncPendingReportCount(ReportTargetType type, String targetId) {
        long pending = reportRepository.countByTargetTypeAndTargetIdAndStatus(type, targetId, ReportStatus.PENDING);
        Query byId = Query.query(Criteria.where("_id").is(targetId));
        Update setPending = Update.update("pendingReportCount", pending);
        if (type == ReportTargetType.REVIEW) {
            mongoTemplate.updateFirst(byId, setPending, ReviewDocument.class);
        } else if (type == ReportTargetType.REVIEW_REPLY) {
            mongoTemplate.updateFirst(byId, setPending, ReviewReplyDocument.class);
        } else {
            mongoTemplate.updateFirst(byId, setPending, CommentDocument.class);
        }
    }

    private record TargetSnapshot(String snippet, String status, long version) {}

    private TargetSnapshot loadTargetSnapshot(ReportTargetType type, String id) {
        if (type == ReportTargetType.REVIEW) {
            ReviewDocument r = reviewRepository.findById(id)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET"));
            String snippet = r.getContent() != null ? r.getContent() : (r.getRating() + " sao");
            return new TargetSnapshot(snippet, r.getStatus().name(), r.getVersion());
        }
        if (type == ReportTargetType.REVIEW_REPLY) {
            ReviewReplyDocument reply = replyRepository.findById(id)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET"));
            return new TargetSnapshot(reply.getContent(), reply.getStatus().name(), reply.getVersion());
        }
        CommentDocument c = commentRepository.findById(id)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET"));
        return new TargetSnapshot(c.getContent(), c.getStatus().name(), c.getVersion());
    }

    private List<ReportItem> mapReportItems(List<InteractionReportDocument> docs) {
        return mapReportItems(docs, Map.of());
    }

    private List<ReportItem> mapReportItems(List<InteractionReportDocument> docs, Map<String, Long> groupCounts) {
        if (docs.isEmpty()) return List.of();
        Map<String, InternalUserResponse> usersMap = helper.usersById(
                docs.stream().map(InteractionReportDocument::getReporterId).collect(Collectors.toSet()));
        return docs.stream().map(r -> {
            TargetSnapshot snap;
            try {
                snap = loadTargetSnapshot(r.getTargetType(), r.getTargetId());
            } catch (Exception missing) {
                snap = new TargetSnapshot("", "UNKNOWN", r.getTargetVersion());
            }
            long count = groupCounts.getOrDefault(r.getId(), r.getStatus() == ReportStatus.PENDING ? 1L : 0L);
            return toReportItem(r, snap, usersMap, count);
        }).toList();
    }

    private static ReportItem toReportItem(
            InteractionReportDocument r, TargetSnapshot snap, Map<String, InternalUserResponse> usersMap, long groupCount) {
        InternalUserResponse reporter = usersMap.get(r.getReporterId());
        InteractionReportDocument.Resolution res = r.getResolution();
        return new ReportItem(
                r.getId(), r.getTargetType().name(), r.getTargetId(), r.getTargetVersion(),
                r.getReporterId(), InteractionHelper.displayUserName(reporter, "Người dùng"),
                r.getReason().name(), r.getDescription(), r.getStatus().name(),
                snap.snippet(), snap.status(), groupCount,
                res != null ? res.getResolvedBy() : null,
                res != null ? res.getResolvedAt() : null,
                res != null && res.getAction() != null ? res.getAction().name() : null,
                res != null ? res.getNote() : null,
                r.getCreatedAt(), r.getUpdatedAt()
        );
    }

    private static ReportTargetType parseTargetType(String raw) {
        try {
            return ReportTargetType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET");
        }
    }

    private static ReportReason parseReason(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REPORT_REASON");
        }
        try {
            return ReportReason.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REPORT_REASON");
        }
    }

    private static Sort adminSort(String field, String direction) {
        Sort.Direction order = "ASC".equalsIgnoreCase(direction) ? Sort.Direction.ASC : Sort.Direction.DESC;
        return Sort.by(new Sort.Order(order, field), Sort.Order.asc("_id"));
    }

}
