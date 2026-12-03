package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.config.InteractionMongoTx;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.document.InteractionReactionDocument;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentAuthorType;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReactionTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReactionType;
import com.haloticket.event_service.interaction.repository.CommentRepository;
import com.haloticket.event_service.interaction.repository.InteractionReactionRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Nghiệp vụ bình luận bài viết Blog và Hỏi đáp sự kiện (không có Rating sao, không yêu cầu mua vé). */
@Service
@RequiredArgsConstructor
public class CommentService {

    private final CommentRepository commentRepository;
    private final InteractionReactionRepository reactionRepository;
    private final BlogPostRepository blogPostRepository;
    private final BlogRevisionRepository blogRevisionRepository;
    private final EventRepository eventRepository;
    private final OrganizerAccessService organizerAccessService;
    private final InteractionHelper helper;
    private final InteractionRateLimiter rateLimiter;
    private final InteractionNotificationService notificationService;
    private final InteractionMongoTx interactionMongoTx;
    private final MongoTemplate mongoTemplate;

    public PageResult<CommentItem> listBlogComments(
            String postIdOrSlug, int page, int pageSize, String sortBy, String viewerUserId) {
        return listBlogComments(postIdOrSlug, page, pageSize, sortBy, null, viewerUserId);
    }

    public PageResult<CommentItem> listBlogComments(
            String postIdOrSlug, int page, int pageSize, String sortBy, String focusId, String viewerUserId) {
        String postId = validatePublicTarget(CommentTargetType.BLOG_POST, postIdOrSlug);
        Sort.Direction direction = "oldest".equalsIgnoreCase(sortBy) ? Sort.Direction.ASC : Sort.Direction.DESC;
        return listTopLevel(CommentTargetType.BLOG_POST, postId, null, page, pageSize, direction, focusId, viewerUserId, List.of());
    }

    public PageResult<CommentItem> listEventQuestions(String eventId, String keyword, int page, int pageSize) {
        return listEventQuestions(eventId, keyword, page, pageSize, null);
    }

    public PageResult<CommentItem> listEventQuestions(
            String eventId, String keyword, int page, int pageSize, String focusId) {
        Event event = eventRepository.findById(eventId)
                .filter(CommentService::isPublicEvent)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Không tìm thấy sự kiện công khai"));
        return listTopLevel(CommentTargetType.EVENT, event.getId(), keyword, page, pageSize, Sort.Direction.DESC, focusId, null, List.of());
    }

    public PageResult<CommentItem> listEventQuestionsForOrganizer(
            String eventId, String userId, String keyword, Boolean answered, LocalDate dateFrom, LocalDate dateTo,
            int page, int pageSize) {
        return listEventQuestionsForOrganizer(eventId, userId, keyword, answered, dateFrom, dateTo, page, pageSize, null);
    }

    public PageResult<CommentItem> listEventQuestionsForOrganizer(
            String eventId, String userId, String keyword, Boolean answered, LocalDate dateFrom, LocalDate dateTo,
            int page, int pageSize, String focusId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        if (!organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.QUESTION_READ, OrganizerPermission.QUESTION_READ, EventAccessService.isPlatformAdmin())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }
        List<Criteria> filters = new ArrayList<>();
        InteractionHelper.appendDateRange(filters, dateFrom, dateTo);
        if (answered != null) {
            Query officialReplies = Query.query(Criteria.where("targetType").is(CommentTargetType.EVENT)
                    .and("targetId").is(eventId).and("authorType").is(CommentAuthorType.ORGANIZER)
                    .and("status").is(CommentStatus.PUBLISHED).and("parentId").ne(null));
            List<String> answeredIds = mongoTemplate.findDistinct(officialReplies, "parentId", CommentDocument.class, String.class);
            filters.add(answered ? Criteria.where("id").in(answeredIds) : Criteria.where("id").nin(answeredIds));
        }
        return listTopLevel(CommentTargetType.EVENT, eventId, keyword, page, pageSize, Sort.Direction.DESC, focusId, null, filters);
    }

    public CommentLikeResponse setBlogCommentLike(String commentId, String userId, boolean liked) {
        CommentDocument comment = commentRepository.findById(commentId)
                .filter(c -> c.getTargetType() == CommentTargetType.BLOG_POST && c.getStatus() == CommentStatus.PUBLISHED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND"));
        validatePublicTarget(CommentTargetType.BLOG_POST, comment.getTargetId());
        if (comment.getParentId() != null && commentRepository.findById(comment.getParentId())
                .filter(parent -> parent.getStatus() == CommentStatus.PUBLISHED).isEmpty()) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND");
        }

        var reaction = reactionRepository.findByTargetTypeAndTargetIdAndUserIdAndType(
                ReactionTargetType.COMMENT, commentId, userId, ReactionType.LIKE);
        if (!liked) {
            reaction.ifPresent(reactionRepository::delete);
        } else if (reaction.isEmpty()) {
            BlogPost post = blogPostRepository.findById(comment.getTargetId()).orElse(null);
            BlogRevision revision = post != null && post.getPublishedRevisionId() != null
                    ? blogRevisionRepository.findById(post.getPublishedRevisionId()).orElse(null)
                    : null;
            try {
                interactionMongoTx.run(() -> {
                    InteractionReactionDocument saved = reactionRepository.save(InteractionReactionDocument.builder()
                            .targetType(ReactionTargetType.COMMENT)
                            .targetId(commentId)
                            .userId(userId)
                            .type(ReactionType.LIKE)
                            .createdAt(Instant.now())
                            .build());
                    if (comment.getAuthorId() != null
                            && !userId.equals(comment.getAuthorId())
                            && comment.getAuthorType() != CommentAuthorType.ORGANIZER) {
                        notificationService.notifyBlogCommentLiked(post, revision, comment, saved, userId);
                    }
                });
            } catch (DuplicateKeyException ignored) {
                // An overlapping request already created the same like.
            } catch (RuntimeException ex) {
                if (!InteractionMongoTx.isWriteConflict(ex)) {
                    throw ex;
                }
            }
        }
        return new CommentLikeResponse(
                reactionRepository.countByTargetTypeAndTargetIdAndType(ReactionTargetType.COMMENT, commentId, ReactionType.LIKE),
                liked);
    }

    public CommentItem createComment(String userId, CreateCommentRequest request) {
        rateLimiter.checkCommentCreate(userId);
        if (request == null || request.targetType() == null || request.targetId() == null || request.targetId().isBlank()) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET");
        }
        CommentTargetType targetType;
        try {
            targetType = CommentTargetType.valueOf(request.targetType().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET");
        }
        String content = InteractionHelper.requireContent(request.content());
        String canonicalTargetId = validatePublicTarget(targetType, request.targetId().trim());

        String parentId = null;
        String rootId = null;
        String replyToCommentId = null;
        String replyToUserId = null;
        CommentDocument directParent = null;
        CommentDocument rootDoc = null;
        if (request.parentId() != null && !request.parentId().isBlank()) {
            directParent = commentRepository.findById(request.parentId().trim())
                    .filter(c -> c.getStatus() == CommentStatus.PUBLISHED)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Không tìm thấy bình luận cha"));
            if (directParent.getTargetType() != targetType || !canonicalTargetId.equals(directParent.getTargetId())) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET", "Bình luận cha không khớp đối tượng");
            }
            // Giới hạn hiển thị 1 cấp phản hồi bằng cách gắn về rootId
            rootId = directParent.getRootId() != null && !directParent.getRootId().isBlank()
                    ? directParent.getRootId() : directParent.getId();
            parentId = rootId;
            rootDoc = rootId.equals(directParent.getId())
                    ? directParent
                    : commentRepository.findById(rootId).orElse(directParent);
            if (!directParent.getId().equals(rootId)) {
                replyToCommentId = directParent.getId();
                replyToUserId = directParent.getAuthorId();
            }
        }

        BlogPost blogPost = targetType == CommentTargetType.BLOG_POST
                ? blogPostRepository.findById(canonicalTargetId).orElse(null)
                : null;
        BlogRevision blogRevision = blogPost != null && blogPost.getPublishedRevisionId() != null
                ? blogRevisionRepository.findById(blogPost.getPublishedRevisionId()).orElse(null)
                : null;
        Event event = targetType == CommentTargetType.EVENT
                ? eventRepository.findByIdInWithOrganizers(List.of(canonicalTargetId)).stream().findFirst().orElse(null)
                : null;

        Instant now = Instant.now();
        CommentDocument draft = CommentDocument.builder()
                .targetType(targetType)
                .targetId(canonicalTargetId)
                .authorId(userId)
                .authorType(CommentAuthorType.USER)
                .parentId(parentId)
                .rootId(rootId)
                .replyToCommentId(replyToCommentId)
                .replyToUserId(replyToUserId)
                .content(content)
                .risk(InteractionRisk.queued(false))
                .status(CommentStatus.PUBLISHED)
                .replyCount(0)
                .pendingReportCount(0)
                .version(1L)
                .createdAt(now)
                .updatedAt(now)
                .build();

        final CommentDocument finalDirectParent = directParent;
        final CommentDocument finalRootDoc = rootDoc;
        CommentDocument saved = interactionMongoTx.execute(() -> {
            CommentDocument persisted = commentRepository.save(draft);
            if (finalRootDoc != null) {
                mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(finalRootDoc.getId())),
                        new Update().inc("replyCount", 1), CommentDocument.class);
                if (targetType == CommentTargetType.BLOG_POST) {
                    notificationService.notifyBlogCommentReplied(blogPost, blogRevision, finalRootDoc, finalDirectParent, persisted);
                } else {
                    notificationService.notifyEventQuestionCustomerReplied(event, finalRootDoc, finalDirectParent, persisted);
                }
            } else if (targetType == CommentTargetType.BLOG_POST) {
                notificationService.notifyBlogCommentCreated(blogPost, blogRevision, persisted);
            } else if (targetType == CommentTargetType.EVENT) {
                notificationService.notifyEventQuestionCreated(event, persisted);
            }
            return persisted;
        });

        return mapSingleComment(saved, List.of());
    }

    public CommentItem replyToQuestionAsOrganizer(String questionId, String userId, String rawContent) {
        String content = InteractionHelper.requireContent(rawContent);
        CommentDocument target = commentRepository.findById(questionId)
                .filter(c -> c.getStatus() != CommentStatus.DELETED && c.getTargetType() == CommentTargetType.EVENT)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Không tìm thấy câu hỏi"));

        Event event = eventRepository.findByIdInWithOrganizers(List.of(target.getTargetId())).stream()
                .findFirst()
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        if (!organizerAccessService.canAccessEventInteraction(
                userId, event, Permission.QUESTION_REPLY, OrganizerPermission.QUESTION_REPLY, EventAccessService.isPlatformAdmin())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        String rootId = target.getRootId() != null && !target.getRootId().isBlank() ? target.getRootId() : target.getId();
        CommentDocument rootDoc = rootId.equals(target.getId()) ? target : commentRepository.findById(rootId).orElse(target);
        String organizerId = OrganizerAccessService.resolvePrimaryOrganizerId(event);

        Instant now = Instant.now();
        CommentDocument draftReply = CommentDocument.builder()
                .targetType(CommentTargetType.EVENT)
                .targetId(event.getId())
                .organizerId(organizerId)
                .authorId(userId)
                .authorType(CommentAuthorType.ORGANIZER)
                .parentId(rootId)
                .rootId(rootId)
                .content(content)
                .risk(InteractionRisk.queued(false))
                .status(CommentStatus.PUBLISHED)
                .replyCount(0)
                .pendingReportCount(0)
                .version(1L)
                .createdAt(now)
                .updatedAt(now)
                .build();

        CommentDocument savedReply = interactionMongoTx.execute(() -> {
            CommentDocument persisted = commentRepository.save(draftReply);
            mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(rootDoc.getId())),
                    new Update().inc("replyCount", 1), CommentDocument.class);
            notificationService.notifyEventQuestionOrganizerReplied(event, rootDoc, persisted);
            return persisted;
        });

        return mapSingleComment(savedReply, List.of());
    }

    public CommentItem updateComment(String commentId, String userId, String rawContent) {
        String content = InteractionHelper.requireContent(rawContent);
        CommentDocument doc = commentRepository.findById(commentId)
                .filter(c -> c.getStatus() != CommentStatus.DELETED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND"));
        if (!userId.equals(doc.getAuthorId())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "COMMENT_ACCESS_DENIED");
        }
        var updated = mongoTemplate.findAndModify(Query.query(Criteria.where("_id").is(commentId).and("authorId").is(userId)
                        .and("status").ne(CommentStatus.DELETED)),
                new Update().set("content", content).set("risk", InteractionRisk.queued(true))
                        .inc("version", 1).set("updatedAt", Instant.now()),
                FindAndModifyOptions.options().returnNew(true), CommentDocument.class);
        if (updated == null) throw new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND");
        return mapSingleComment(updated, List.of());
    }

    public void deleteComment(String commentId, String userId) {
        CommentDocument doc = commentRepository.findById(commentId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND"));
        if (!userId.equals(doc.getAuthorId())) {
            throw new InteractionException(HttpStatus.FORBIDDEN, "COMMENT_ACCESS_DENIED");
        }
        if (doc.getStatus() == CommentStatus.DELETED) {
            return;
        }
        Instant now = Instant.now();
        var previous = mongoTemplate.findAndModify(Query.query(Criteria.where("_id").is(commentId).and("authorId").is(userId)
                        .and("status").ne(CommentStatus.DELETED)),
                Update.update("status", CommentStatus.DELETED).set("deletedAt", now).set("updatedAt", now),
                CommentDocument.class);
        if (previous != null && previous.getStatus() == CommentStatus.PUBLISHED
                && previous.getParentId() != null && !previous.getParentId().isBlank()) {
            mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(previous.getParentId()).and("replyCount").gt(0)),
                    new Update().inc("replyCount", -1), CommentDocument.class);
        }
    }

    private PageResult<CommentItem> listTopLevel(
            CommentTargetType targetType, String targetId, String keyword, int page, int pageSize,
            Sort.Direction direction, String focusId, String viewerUserId, List<Criteria> filters) {
        int safePage = InteractionHelper.clampPage(page);
        int safeSize = InteractionHelper.clampPageSize(pageSize);

        List<Criteria> criteria = new ArrayList<>(filters);
        criteria.add(Criteria.where("targetType").is(targetType));
        criteria.add(Criteria.where("targetId").is(targetId));
        criteria.add(Criteria.where("status").is(CommentStatus.PUBLISHED));
        criteria.add(Criteria.where("parentId").isNull());
        if (keyword != null && !keyword.isBlank()) {
            criteria.add(Criteria.where("content").regex(Pattern.quote(keyword.trim()), "i"));
        }

        if (focusId != null && !focusId.isBlank()) {
            CommentDocument root = resolveFocusedRootComment(targetType, targetId, focusId.trim(), criteria);
            long rank = InteractionHelper.countBefore(
                    mongoTemplate,
                    criteria,
                    List.of(new InteractionHelper.SortOrderValue("createdAt", direction, root.getCreatedAt())),
                    root.getId(),
                    CommentDocument.class);
            safePage = (int) (rank / safeSize);
        }

        Criteria combined = new Criteria().andOperator(criteria.toArray(new Criteria[0]));
        long total = mongoTemplate.count(new Query(combined), CommentDocument.class);
        if (total == 0) {
            return InteractionHelper.pageResult(List.of(), safePage, safeSize, 0);
        }

        Sort sort = Sort.by(new Sort.Order(direction, "createdAt"), Sort.Order.asc("_id"));
        List<CommentDocument> parents = mongoTemplate.find(
                new Query(combined).with(PageRequest.of(safePage, safeSize, sort)), CommentDocument.class);
        List<String> parentIds = parents.stream().map(CommentDocument::getId).toList();
        List<CommentDocument> children = parentIds.isEmpty()
                ? List.of()
                : commentRepository.findByParentIdInAndStatusOrderByCreatedAtAscIdAsc(parentIds, CommentStatus.PUBLISHED);

        Set<String> userIds = new LinkedHashSet<>();
        Set<String> orgIds = new LinkedHashSet<>();
        for (CommentDocument c : parents) collectActors(c, userIds, orgIds);
        for (CommentDocument c : children) collectActors(c, userIds, orgIds);

        Map<String, InternalUserResponse> usersMap = helper.usersById(userIds);
        Map<String, EventOrganizer> orgsMap = helper.organizersById(orgIds);
        List<String> likeTargetIds = targetType == CommentTargetType.BLOG_POST
                ? Stream.concat(parents.stream(), children.stream()).map(CommentDocument::getId).toList()
                : List.of();
        var likes = commentLikes(likeTargetIds, viewerUserId);

        Map<String, List<CommentItem>> repliesByParent = children.stream()
                .collect(Collectors.groupingBy(CommentDocument::getParentId,
                        Collectors.mapping(c -> toItem(c, usersMap, orgsMap, List.of(), likes), Collectors.toList())));

        List<CommentItem> items = parents.stream()
                .map(p -> toItem(p, usersMap, orgsMap, repliesByParent.getOrDefault(p.getId(), List.of()), likes))
                .toList();
        return InteractionHelper.pageResult(items, safePage, safeSize, total);
    }

    private CommentDocument resolveFocusedRootComment(
            CommentTargetType targetType, String targetId, String focusId, List<Criteria> topLevelCriteria) {
        CommentDocument target = commentRepository.findById(focusId)
                .filter(c -> c.getTargetType() == targetType
                        && targetId.equals(c.getTargetId())
                        && c.getStatus() == CommentStatus.PUBLISHED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND"));
        CommentDocument root = target;
        if (target.getParentId() != null && !target.getParentId().isBlank()) {
            root = commentRepository.findById(target.getParentId())
                    .filter(parent -> parent.getTargetType() == targetType
                            && targetId.equals(parent.getTargetId())
                            && parent.getStatus() == CommentStatus.PUBLISHED
                            && parent.getParentId() == null)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND"));
        }
        if (!InteractionHelper.existsWithId(mongoTemplate, topLevelCriteria, root.getId(), CommentDocument.class)) {
            throw new InteractionException(HttpStatus.NOT_FOUND, "INTERACTION_TARGET_NOT_FOUND");
        }
        return root;
    }

    private CommentItem mapSingleComment(CommentDocument doc, List<CommentItem> replies) {
        Set<String> userIds = new LinkedHashSet<>();
        Set<String> orgIds = new LinkedHashSet<>();
        collectActors(doc, userIds, orgIds);
        Map<String, InternalUserResponse> usersMap = helper.usersById(userIds);
        Map<String, EventOrganizer> orgsMap = helper.organizersById(orgIds);
        var likeTargetIds = doc.getTargetType() == CommentTargetType.BLOG_POST ? List.of(doc.getId()) : List.<String>of();
        return toItem(doc, usersMap, orgsMap, replies, commentLikes(likeTargetIds, doc.getAuthorId()));
    }

    private record CommentLikes(Map<String, Long> counts, Set<String> viewerLikes) {}

    private CommentLikes commentLikes(List<String> ids, String viewerUserId) {
        if (ids.isEmpty()) return new CommentLikes(Map.of(), Set.of());
        Criteria criteria = Criteria.where("targetType").is(ReactionTargetType.COMMENT.name())
                .and("type").is(ReactionType.LIKE.name()).and("targetId").in(ids);
        var aggregation = Aggregation.newAggregation(Aggregation.match(criteria),
                Aggregation.group("targetId").count().as("total"));
        Map<String, Long> counts = mongoTemplate.aggregate(aggregation, "interaction_reactions", Document.class)
                .getMappedResults().stream().collect(Collectors.toMap(row -> row.getString("_id"),
                        row -> ((Number) row.get("total")).longValue()));
        Set<String> viewerLikes = viewerUserId == null ? Set.of() : reactionRepository
                .findByTargetTypeAndTargetIdInAndUserIdAndType(ReactionTargetType.COMMENT, ids, viewerUserId, ReactionType.LIKE)
                .stream().map(InteractionReactionDocument::getTargetId).collect(Collectors.toSet());
        return new CommentLikes(counts, viewerLikes);
    }

    private static void collectActors(CommentDocument c, Set<String> userIds, Set<String> orgIds) {
        if (c.getAuthorType() == CommentAuthorType.USER && c.getAuthorId() != null) {
            userIds.add(c.getAuthorId());
        }
        if (c.getOrganizerId() != null && !c.getOrganizerId().isBlank()) {
            orgIds.add(c.getOrganizerId());
        }
    }

    private static CommentItem toItem(
            CommentDocument c,
            Map<String, InternalUserResponse> usersMap,
            Map<String, EventOrganizer> orgsMap,
            List<CommentItem> replies,
            CommentLikes likes) {
        EventOrganizer org = c.getOrganizerId() != null ? orgsMap.get(c.getOrganizerId()) : null;
        InternalUserResponse user = c.getAuthorId() != null ? usersMap.get(c.getAuthorId()) : null;
        String authorName;
        String authorAvatar;
        if (c.getAuthorType() == CommentAuthorType.ORGANIZER) {
            authorName = InteractionHelper.displayOrganizerName(org);
            authorAvatar = org != null ? org.getAvatarUrl() : null;
        } else if (c.getAuthorType() == CommentAuthorType.ADMIN) {
            authorName = "HaloTicket";
            authorAvatar = null;
        } else {
            authorName = InteractionHelper.displayUserName(user, "Khách hàng");
            authorAvatar = user != null ? user.getAvatarUrl() : null;
        }
        return new CommentItem(
                c.getId(),
                c.getTargetType().name(),
                c.getTargetId(),
                c.getAuthorType() == CommentAuthorType.ORGANIZER ? null : c.getAuthorId(),
                authorName,
                authorAvatar,
                c.getAuthorType().name(),
                c.getOrganizerId(),
                org != null ? InteractionHelper.displayOrganizerName(org) : null,
                InteractionHelper.isVerified(org),
                c.getParentId(),
                c.getRootId(),
                c.getContent(),
                c.getStatus().name(),
                c.getReplyCount(),
                likes.counts().getOrDefault(c.getId(), 0L),
                likes.viewerLikes().contains(c.getId()),
                replies,
                c.getCreatedAt(),
                c.getUpdatedAt()
        );
    }

    private String validatePublicTarget(CommentTargetType targetType, String targetId) {
        if (targetType == CommentTargetType.BLOG_POST) {
            BlogPost post = blogPostRepository.findById(targetId)
                    .or(() -> blogPostRepository.findBySlug(targetId))
                    .filter(p -> p.getStatus() == BlogModel.PostStatus.PUBLISHED && p.getPublishedRevisionId() != null)
                    .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Bài viết không tồn tại hoặc chưa xuất bản"));
            return post.getId();
        }
        Event event = eventRepository.findById(targetId)
                .filter(CommentService::isPublicEvent)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET", "Sự kiện không tồn tại hoặc chưa công khai"));
        return event.getId();
    }

    private static boolean isPublicEvent(Event event) {
        if (event == null) return false;
        boolean publicStatus = event.getEventStatus() == EventStatus.APPROVED
                || event.getEventStatus() == EventStatus.LIVE
                || event.getEventStatus() == EventStatus.COMPLETED;
        return publicStatus && !Boolean.TRUE.equals(event.getIsPrivate());
    }
}
