package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.ModerationLog;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionTag;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.model.BlogModel.Action;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.blog.service.BlogAssembler.Loaded;
import com.haloticket.event_service.blog.service.BlogContentValidator.Analysis;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.event.repository.EventRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Mọi thao tác ghi đối với bài viết và phiên bản Blog.
 * <p>
 * Kiểm soát đồng thời: mỗi chuyển trạng thái đều khóa dòng bi quan trên {@code blog_posts}, đồng thời yêu cầu client gửi lại
 * {@code expectedRevisionId} và {@code expectedVersion} (lệch trả 409) kết hợp {@code @Version} lạc quan để ngăn gửi duyệt hoặc duyệt trùng.
 * <p>
 * Chỉnh sửa nội dung bài đã xuất bản hoặc bị từ chối luôn tạo phiên bản nháp mới.
 */
@Service
@RequiredArgsConstructor
public class BlogPostService {
    private static final int MAX_TAGS = 10;
    private static final int MAX_EVENTS = 10;
    private static final int MAX_REASON = 2000;

    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final BlogRevisionTagRepository revisionTags;
    private final BlogRevisionEventRepository revisionEvents;
    private final BlogCategoryRepository categories;
    private final BlogTagRepository tags;
    private final BlogModerationLogRepository logs;
    private final BlogContentValidator validator;
    private final BlogMediaService media;
    private final BlogEventVisibility visibility;
    private final BlogAuthorization authorization;
    private final BlogAssembler assembler;
    private final ApplicationEventPublisher publisher;
    private final EventRepository eventRepository;
    private final BlogRiskService risk;

    @PersistenceContext
    private EntityManager entityManager;

    private record Draft(String title, String excerpt, Analysis content, String categoryId, List<String> tagIds,
                         List<String> eventIds, String coverMediaId, String coverAlt, String coverCaption, String seoTitle,
                         String seoDescription, Boolean featuredRequested) {}

    // ----- create / draft -------------------------------------------------------------------------------------------------

    /** Creates a post with its first DRAFT revision. Organizer posts need event permission; admin posts are official. */
    @Transactional
    public ManagePost create(BlogActor actor, boolean adminApi, DraftRequest request) {
        Draft draft = merge(null, request);
        String organizerId = null;
        String organizerProfileId = null;
        if (adminApi) {
            requireEventsExist(draft.eventIds());
        } else {
            for (String eventId : draft.eventIds()) authorization.requireManage(actor, eventId);
            organizerProfileId = resolveOrganizerProfileId(actor, draft.eventIds(), request.organizerProfileId(), null);
            organizerId = authorization.requireCreate(actor, draft.eventIds(), organizerProfileId);
        }
        media.requireUsable(mediaIds(draft), uploaders(actor, organizerId));
        BlogPost post = new BlogPost();
        post.setSlug(uniqueSlug(draft.title()));
        post.setAuthorId(actor.userId());
        post.setAuthorType(adminApi ? AuthorType.ADMIN : AuthorType.ORGANIZER);
        post.setOrganizerId(organizerId);
        post.setOrganizerProfileId(organizerProfileId);
        post.setStatus(PostStatus.DRAFT);
        post = posts.save(post);
        BlogRevision revision = newRevision(post, actor, draft);
        post.setLatestRevisionId(revision.getId());
        log(post, revision.getId(), Action.CREATE, null, RevisionStatus.DRAFT.name(), actor, null);
        return assembler.manage(post, true);
    }

    /**
     * Saves a draft. A DRAFT revision is edited in place; if the latest revision is REJECTED, WITHDRAWN or APPROVED a new
     * DRAFT revision is created from it, so the approved/published revision is never touched. A PENDING_REVIEW revision cannot
     * be edited (409 BLOG_REVISION_PENDING): withdraw it first.
     */
    @Transactional
    public ManagePost updateDraft(BlogActor actor, boolean adminApi, String postId, DraftRequest request) {
        BlogPost post = lock(postId);
        guardEdit(post, actor, adminApi);
        BlogRevision latest = latest(post);
        checkExpected(post, latest, request.expectedRevisionId(), request.expectedVersion());
        requireNotArchived(post);
        if (latest.getStatus() == RevisionStatus.PENDING_REVIEW) throw conflict("BLOG_REVISION_PENDING", "withdraw the pending revision before editing");
        Loaded base = assembler.loadOne(latest.getId());
        Draft draft = merge(base, request);
        if (adminApi) {
            requireEventsExist(draft.eventIds());
        } else {
            authorization.requireEdit(post, actor, draft.eventIds());
            String nextProfileId = resolveOrganizerProfileId(
                    actor, draft.eventIds(), request.organizerProfileId(), post.getOrganizerProfileId());
            if (!Objects.equals(nextProfileId, post.getOrganizerProfileId())) {
                post.setOrganizerProfileId(nextProfileId);
            }
        }
        media.requireUsable(mediaIds(draft), uploaders(actor, post.getOrganizerId()));
        if (latest.getStatus() == RevisionStatus.DRAFT) {
            apply(latest, draft);
            boolean linksChanged = replaceLinks(latest.getId(), draft.tagIds(), draft.eventIds());
            // Cập nhật updatedAt đơn điệu khi chỉ đổi tag/sự kiện để Hibernate flush và tăng @Version ngay lập tức.
            if (linksChanged) touchRevision(latest);
            revisions.save(latest);
        } else {
            BlogRevision created = newRevision(post, actor, draft);
            post.setLatestRevisionId(created.getId());
        }
        posts.save(post);
        // Flush trước khi tạo DTO để @Version mới nhất của revision được trả về cho client.
        entityManager.flush();
        return assembler.manage(post, true);
    }

    // ----- organizer lifecycle -----------------------------------------------------------------------------------------------

    /** DRAFT -> PENDING_REVIEW. Revalidates everything: completeness, content, media and BLOG_MANAGE on every linked event. */
    @Transactional
    public ManagePost submit(BlogActor actor, String postId, ActionRequest request) {
        BlogPost post = lock(postId);
        authorization.requireVisible(post, actor);
        if (post.getAuthorType() != AuthorType.ORGANIZER) throw forbidden("BLOG_ADMIN_POST_USES_PUBLISH");
        BlogRevision latest = latest(post);
        checkExpected(post, latest, request.expectedRevisionId(), request.expectedVersion());
        requireNotArchived(post);
        if (latest.getStatus() == RevisionStatus.PENDING_REVIEW) throw conflict("BLOG_ALREADY_PENDING", "revision is already awaiting review");
        if (latest.getStatus() != RevisionStatus.DRAFT) throw conflict("BLOG_INVALID_STATE", "only a DRAFT revision can be submitted");
        Loaded loaded = assembler.loadOne(latest.getId());
        authorization.requireEdit(post, actor, loaded.eventIds());
        Analysis analysis = requireComplete(latest, loaded);
        media.requireUsable(allMedia(latest, analysis), uploaders(actor, post.getOrganizerId()));
        latest.setStatus(RevisionStatus.PENDING_REVIEW);
        latest.setSubmittedAt(LocalDateTime.now());
        latest.setRejectionReason(null);
        revisions.save(latest);
        log(post, latest.getId(), Action.SUBMIT, RevisionStatus.DRAFT.name(), RevisionStatus.PENDING_REVIEW.name(), actor, null);
        risk.queueOnSubmit(post, loaded, actor);
        emit(BlogDomainEvent.Type.SUBMITTED, post, latest.getId(), actor, null);
        entityManager.flush();
        return assembler.manage(post, true);
    }

    /** PENDING_REVIEW -> WITHDRAWN, only while nobody has processed it. */
    @Transactional
    public ManagePost withdraw(BlogActor actor, String postId, ActionRequest request) {
        BlogPost post = lock(postId);
        authorization.requireVisible(post, actor);
        BlogRevision latest = latest(post);
        checkExpected(post, latest, request.expectedRevisionId(), request.expectedVersion());
        if (latest.getStatus() != RevisionStatus.PENDING_REVIEW) throw conflict("BLOG_INVALID_STATE", "no pending revision to withdraw");
        latest.setStatus(RevisionStatus.WITHDRAWN);
        revisions.save(latest);
        log(post, latest.getId(), Action.WITHDRAW, RevisionStatus.PENDING_REVIEW.name(), RevisionStatus.WITHDRAWN.name(), actor, null);
        emit(BlogDomainEvent.Type.WITHDRAWN, post, latest.getId(), actor, null);
        entityManager.flush();
        return assembler.manage(post, true);
    }

    /**
     * PUBLISHED -> UNPUBLISHED for the owner/scoped members (organizer API) or any post (admin, reason required). The published
     * revision stays recorded; featured state is cleared. When expectedRevisionId is sent it must be the published revision.
     */
    @Transactional
    public ManagePost unpublish(BlogActor actor, boolean adminApi, String postId, ActionRequest request) {
        BlogPost post = lock(postId);
        if (!adminApi) authorization.requireVisible(post, actor);
        if (post.getStatus() != PostStatus.PUBLISHED) throw conflict("BLOG_INVALID_STATE", "post is not published");
        if (request.expectedRevisionId() != null && !request.expectedRevisionId().equals(post.getPublishedRevisionId())) {
            throw conflict("BLOG_STALE_REVISION", "published revision changed");
        }
        if (request.expectedVersion() != null) {
            BlogRevision published = revisions.findById(post.getPublishedRevisionId()).orElseThrow(() -> notFound("BLOG_REVISION_NOT_FOUND"));
            if (!Objects.equals(published.getVersion(), request.expectedVersion())) throw conflict("BLOG_STALE_VERSION", "revision version changed");
        }
        String reason = request.reason() == null ? null : request.reason().trim();
        if (adminApi && (reason == null || reason.length() < 3)) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_REASON_REQUIRED", "a reason is required to unpublish");
        if (reason != null && reason.length() > MAX_REASON) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_REASON_TOO_LONG");
        post.setStatus(PostStatus.UNPUBLISHED);
        post.setFeatured(false);
        post.setFeaturedOrder(null);
        posts.save(post);
        log(post, post.getPublishedRevisionId(), Action.UNPUBLISH, PostStatus.PUBLISHED.name(), PostStatus.UNPUBLISHED.name(), actor, reason);
        emit(BlogDomainEvent.Type.UNPUBLISHED, post, post.getPublishedRevisionId(), actor, reason);
        return assembler.manage(post, true);
    }

    // ----- admin lifecycle ------------------------------------------------------------------------------------------------------

    /**
     * Admin publishes an official post (DRAFT revision -> APPROVED + published), or republishes an UNPUBLISHED post whose latest
     * revision is the approved one. Organizer drafts cannot be published directly; they go through submit and moderation.
     */
    @Transactional
    public ManagePost publish(BlogActor actor, String postId, ActionRequest request) {
        BlogPost post = lock(postId);
        BlogRevision latest = latest(post);
        checkExpected(post, latest, request.expectedRevisionId(), request.expectedVersion());
        requireNotArchived(post);
        if (latest.getStatus() == RevisionStatus.DRAFT) {
            if (post.getAuthorType() != AuthorType.ADMIN) throw forbidden("BLOG_ORGANIZER_POST_NEEDS_SUBMISSION");
            Loaded loaded = assembler.loadOne(latest.getId());
            Analysis analysis = requireComplete(latest, loaded);
            media.requireUsable(allMedia(latest, analysis), Set.of(actor.userId()));
            if (latest.getFeaturedRequested() != null) {
                applyFeatured(post, latest.getFeaturedRequested(), post.isFeatured() ? null : 0);
            }
            publishNow(post, latest, actor, Action.PUBLISH, null, null, null);
            emit(BlogDomainEvent.Type.PUBLISHED, post, latest.getId(), actor, null);
        } else if (latest.getStatus() == RevisionStatus.APPROVED && post.getStatus() == PostStatus.UNPUBLISHED
                && latest.getId().equals(post.getPublishedRevisionId())) {
            Loaded loaded = assembler.loadOne(latest.getId());
            Analysis analysis = requireComplete(latest, loaded);
            media.requireUsable(allMedia(latest, analysis), null);
            post.setStatus(PostStatus.PUBLISHED);
            posts.save(post);
            String reason = request.reason() == null ? null : request.reason().trim();
            if (reason != null && reason.isEmpty()) reason = null;
            log(post, latest.getId(), Action.RESTORE, PostStatus.UNPUBLISHED.name(), PostStatus.PUBLISHED.name(), actor, reason);
            emit(BlogDomainEvent.Type.RESTORED, post, latest.getId(), actor, reason);
        } else {
            throw conflict("BLOG_INVALID_STATE", "nothing to publish: latest revision is " + latest.getStatus());
        }
        entityManager.flush();
        return assembler.manage(post, true);
    }

    /**
     * Admin approves or rejects exactly the pending revision named in the path. The revision must still be the post's latest, in
     * PENDING_REVIEW, and {@code expectedVersion} must match what the admin reviewed. Approving publishes it (superseding the
     * previous published revision); rejecting keeps the previously published revision live and requires a reason.
     */
    @Transactional
    public ManagePost moderate(BlogActor actor, String revisionId, boolean approve, ModerationRequest request) {
        String postId = revisions.findPostIdById(revisionId).orElseThrow(() -> notFound("BLOG_REVISION_NOT_FOUND"));
        BlogPost post = lock(postId);
        BlogRevision revision = revisions.findById(revisionId).orElseThrow(() -> notFound("BLOG_REVISION_NOT_FOUND"));
        if (!revisionId.equals(post.getLatestRevisionId())) throw conflict("BLOG_STALE_REVISION", "this revision is no longer the latest");
        if (request.expectedVersion() == null) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_EXPECTED_REQUIRED", "expectedVersion is required");
        if (!Objects.equals(revision.getVersion(), request.expectedVersion())) throw conflict("BLOG_STALE_VERSION", "revision changed since it was loaded");
        if (revision.getStatus() != RevisionStatus.PENDING_REVIEW) throw conflict("BLOG_INVALID_STATE", "revision is " + revision.getStatus() + ", not pending review");
        if (post.getAuthorType() != AuthorType.ORGANIZER) throw conflict("BLOG_INVALID_STATE", "official posts are not moderated");
        String reason = request.reason() == null ? null : request.reason().trim();
        if (approve) {
            RiskSummary assessment = risk.summaries(List.of(revisionId)).get(revisionId);
            String overrideReason = null;
            if (assessment != null && assessment.riskLevel() == RiskLevel.HIGH) {
                overrideReason = request.overrideReason() instanceof String supplied ? supplied.strip() : null;
                if (!Boolean.TRUE.equals(request.confirmHighRisk()) || overrideReason == null || overrideReason.isBlank()) {
                    throw conflict("BLOG_HIGH_RISK_CONFIRMATION_REQUIRED", "a high-risk approval requires explicit confirmation and an override reason");
                }
                if (overrideReason.length() > MAX_REASON) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_REASON_TOO_LONG");
            }
            Loaded loaded = assembler.loadOne(revisionId);
            Analysis analysis = requireComplete(revision, loaded);
            media.requireUsable(allMedia(revision, analysis), null);
            if (Boolean.TRUE.equals(request.featured()) && Boolean.TRUE.equals(revision.getFeaturedRequested())) {
                applyFeatured(post, true, post.isFeatured() ? null : 0);
            }
            publishNow(post, revision, actor, Action.APPROVE, reason, assessment, overrideReason);
            emit(BlogDomainEvent.Type.APPROVED, post, revisionId, actor, reason);
        } else {
            boolean changesRequested = Boolean.TRUE.equals(request.requestChanges());
            if (reason == null || reason.length() < 3) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_REASON_REQUIRED", "a reason is required to reject");
            if (reason.length() > MAX_REASON) throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_REASON_TOO_LONG");
            revision.setStatus(RevisionStatus.REJECTED);
            revision.setRejectionReason(reason);
            revision.setReviewedBy(actor.userId());
            revision.setReviewedAt(LocalDateTime.now());
            revisions.save(revision);
            log(post, revisionId, changesRequested ? Action.REQUEST_CHANGES : Action.REJECT,
                    RevisionStatus.PENDING_REVIEW.name(), RevisionStatus.REJECTED.name(), actor, reason);
            emit(changesRequested ? BlogDomainEvent.Type.CHANGES_REQUESTED : BlogDomainEvent.Type.REJECTED,
                    post, revisionId, actor, reason);
        }
        entityManager.flush();
        return assembler.manage(post, true);
    }

    /** Admin marks or unmarks a published post as featured (unpublished posts cannot be featured). */
    @Transactional
    public ManagePost setFeatured(BlogActor actor, String postId, FeaturedRequest request) {
        BlogPost post = lock(postId);
        if (request.featured() && post.getStatus() != PostStatus.PUBLISHED) {
            throw conflict("BLOG_INVALID_STATE", "only a published post can be featured");
        }
        Integer order = request.featuredOrder();
        if (request.featured() && order == null) order = posts.maxFeaturedOrder() + 1;
        applyFeatured(post, request.featured(), order);
        posts.save(post);
        log(post, post.getPublishedRevisionId(), request.featured() ? Action.FEATURE : Action.UNFEATURE, post.getStatus().name(),
                post.getStatus().name(), actor, null);
        emit(BlogDomainEvent.Type.FEATURED_CHANGED, post, post.getPublishedRevisionId(), actor, null);
        return assembler.manage(post, false);
    }

    private void applyFeatured(BlogPost post, boolean featured, Integer requestedOrder) {
        if (!featured) {
            post.setFeatured(false);
            post.setFeaturedOrder(null);
            return;
        }
        if (requestedOrder != null) {
            post.setFeaturedOrder(Math.max(0, requestedOrder));
        } else if (post.getFeaturedOrder() == null) {
            post.setFeaturedOrder(posts.maxFeaturedOrder() + 1);
        }
        post.setFeatured(true);
    }

    /** Gỡ phân loại khỏi bản mới nhất và bản đang công khai của một bài. */
    @Transactional
    public ManagePost detachTerms(BlogActor actor, String postId, DetachTermsRequest request) {
        if (!request.category() && !request.tags()) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_FIELD_INVALID");
        }
        BlogPost post = lock(postId);
        BlogRevision latest = latest(post);
        checkExpected(post, latest, request.expectedRevisionId(), request.expectedVersion());
        Set<String> revisionIds = new LinkedHashSet<>();
        revisionIds.add(latest.getId());
        if (post.getPublishedRevisionId() != null) revisionIds.add(post.getPublishedRevisionId());
        boolean changed = false;
        boolean latestChanged = false;
        for (BlogRevision revision : revisions.findAllById(revisionIds)) {
            boolean removeCategory = request.category() && revision.getCategoryId() != null;
            boolean removeTags = request.tags() && !revisionTags.findByRevisionId(revision.getId()).isEmpty();
            if (!removeCategory && !removeTags) continue;
            if (removeCategory) revision.setCategoryId(null);
            if (removeTags) revisionTags.deleteByRevisionId(revision.getId());
            touchRevision(revision);
            log(post, revision.getId(), Action.DETACH_TERMS, revision.getStatus().name(), revision.getStatus().name(), actor, null);
            changed = true;
            if (revision.getId().equals(latest.getId())) latestChanged = true;
        }
        if (changed) {
            if (!latestChanged) touchRevision(latest);
            post.setUpdatedAt(LocalDateTime.now());
            emit(BlogDomainEvent.Type.TAXONOMY_CHANGED, post, latest.getId(), actor, null);
            entityManager.flush();
        }
        return assembler.manage(post, false);
    }

    private void touchRevision(BlogRevision revision) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime current = revision.getUpdatedAt();
        revision.setUpdatedAt(current != null && !now.isAfter(current) ? current.plusNanos(1_000_000) : now);
    }

    // ----- internals --------------------------------------------------------------------------------------------------------

    /** Moves the published pointer to {@code revision}. The only place that does so. */
    private void publishNow(BlogPost post, BlogRevision revision, BlogActor actor, Action action, String note,
                            RiskSummary assessment, String overrideReason) {
        String previousPublished = post.getPublishedRevisionId();
        if (previousPublished != null && !previousPublished.equals(revision.getId())) {
            revisions.findById(previousPublished).ifPresent(old -> {
                if (old.getStatus() == RevisionStatus.APPROVED) {
                    old.setStatus(RevisionStatus.SUPERSEDED);
                    revisions.save(old);
                }
            });
        }
        RevisionStatus before = revision.getStatus();
        revision.setStatus(RevisionStatus.APPROVED);
        revision.setReviewedBy(actor.userId());
        revision.setReviewedAt(LocalDateTime.now());
        revision.setRejectionReason(null);
        revisions.save(revision);
        post.setPublishedRevisionId(revision.getId());
        post.setStatus(PostStatus.PUBLISHED);
        if (post.getPublishedAt() == null) post.setPublishedAt(LocalDateTime.now());
        posts.save(post);
        ModerationLog entry = logEntry(post, revision.getId(), action, before.name(), RevisionStatus.APPROVED.name(), actor, note);
        if (overrideReason != null) {
            entry.setOverrideReason(overrideReason);
            entry.setRiskLevel(assessment.riskLevel().name());
            entry.setRiskScore(assessment.riskScore());
            entry.setRulesetVersion(assessment.rulesetVersion());
        }
        logs.save(entry);
    }

    private BlogPost lock(String id) {
        BlogPost post = posts.findByIdForUpdate(id).orElseThrow(() -> notFound("BLOG_POST_NOT_FOUND"));
        if (post.getDeletedAt() != null) throw notFound("BLOG_POST_NOT_FOUND");
        return post;
    }

    private BlogRevision latest(BlogPost post) {
        return revisions.findById(post.getLatestRevisionId()).orElseThrow(() -> notFound("BLOG_REVISION_NOT_FOUND"));
    }

    private void guardEdit(BlogPost post, BlogActor actor, boolean adminApi) {
        if (adminApi) {
            if (post.getAuthorType() != AuthorType.ADMIN) throw forbidden("BLOG_ORGANIZER_POST_READONLY");
        } else {
            authorization.requireVisible(post, actor);
            if (post.getAuthorType() != AuthorType.ORGANIZER) throw notFound("BLOG_POST_NOT_FOUND");
        }
    }

    private void requireNotArchived(BlogPost post) {
        if (post.getStatus() == PostStatus.ARCHIVED) throw conflict("BLOG_POST_ARCHIVED", "post is archived");
    }

    private void checkExpected(BlogPost post, BlogRevision latest, String expectedRevisionId, Long expectedVersion) {
        if (expectedRevisionId == null || expectedVersion == null) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_EXPECTED_REQUIRED", "expectedRevisionId and expectedVersion are required");
        }
        if (!expectedRevisionId.equals(post.getLatestRevisionId())) {
            throw conflict("BLOG_STALE_REVISION", "latest revision is " + post.getLatestRevisionId());
        }
        if (!Objects.equals(latest.getVersion(), expectedVersion)) {
            throw conflict("BLOG_STALE_VERSION", "revision version is " + latest.getVersion());
        }
    }

    private Analysis requireComplete(BlogRevision revision, Loaded loaded) {
        Analysis analysis = validator.validate(validator.parse(revision.getContentJson()));
        List<String> missing = new ArrayList<>();
        if (revision.getTitle() == null || revision.getTitle().isBlank()) missing.add("title");
        if (revision.getExcerpt() == null || revision.getExcerpt().isBlank()) missing.add("excerpt");
        if (analysis.wordCount() == 0) missing.add("content");
        if (revision.getCategoryId() != null && !categories.findById(revision.getCategoryId()).map(Category::isActive).orElse(false)) {
            missing.add("category");
        }
        if (!missing.isEmpty()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_INCOMPLETE", "missing or invalid: " + missing);
        if (!loaded.eventIds().containsAll(analysis.eventIds())) {
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_EVENT_CARD_NOT_LINKED", "an event card references an event that is not linked");
        }
        return analysis;
    }

    private Draft merge(Loaded base, DraftRequest r) {
        BlogRevision b = base == null ? null : base.revision();
        String title = r.title() != null ? BlogContentValidator.cleanPlain(r.title(), 200, "title") : (b == null ? null : b.getTitle());
        if (title == null || title.isBlank()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_TITLE_REQUIRED");
        String excerpt = r.excerpt() != null ? blankToNull(BlogContentValidator.cleanPlain(r.excerpt(), 500, "excerpt")) : (b == null ? null : b.getExcerpt());
        Object tree = r.content() != null ? r.content() : (b == null ? null : validator.parse(b.getContentJson()));
        Analysis content = validator.validate(tree);

        String categoryId = b == null ? null : b.getCategoryId();
        if (r.categoryId() != null) {
            categoryId = blankToNull(r.categoryId().trim());
            if (categoryId != null && !categories.findById(categoryId).map(Category::isActive).orElse(false)) {
                throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_CATEGORY_INVALID");
            }
        }
        List<String> tagIds = base == null ? List.of() : base.tagIds();
        if (r.tagIds() != null) {
            tagIds = distinct(r.tagIds(), MAX_TAGS, "tagIds");
            if (tags.findAllById(tagIds).size() != tagIds.size()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_TAG_INVALID");
        }
        List<String> eventIds = base == null ? List.of() : base.eventIds();
        if (r.relatedEventIds() != null) eventIds = distinct(r.relatedEventIds(), MAX_EVENTS, "relatedEventIds");
        if (!eventIds.containsAll(content.eventIds())) {
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_EVENT_CARD_NOT_LINKED", "event cards must reference linked events");
        }
        String coverMediaId = r.coverMediaId() != null ? blankToNull(r.coverMediaId().trim()) : (b == null ? null : b.getCoverMediaId());
        String coverAlt = r.coverAlt() != null ? blankToNull(BlogContentValidator.cleanPlain(r.coverAlt(), 300, "coverAlt")) : (b == null ? null : b.getCoverAlt());
        String coverCaption = r.coverCaption() != null ? blankToNull(BlogContentValidator.cleanPlain(r.coverCaption(), 500, "coverCaption")) : (b == null ? null : b.getCoverCaption());
        String seoTitle = r.seoTitle() != null ? blankToNull(BlogContentValidator.cleanPlain(r.seoTitle(), 200, "seoTitle")) : (b == null ? null : b.getSeoTitle());
        String seoDescription = r.seoDescription() != null ? blankToNull(BlogContentValidator.cleanPlain(r.seoDescription(), 320, "seoDescription")) : (b == null ? null : b.getSeoDescription());
        Boolean featuredRequested = r.featuredRequested() != null ? r.featuredRequested() : (b == null ? null : b.getFeaturedRequested());
        return new Draft(title, excerpt, content, categoryId, tagIds, eventIds, coverMediaId, coverAlt, coverCaption, seoTitle, seoDescription, featuredRequested);
    }

    private void apply(BlogRevision r, Draft d) {
        r.setTitle(d.title());
        r.setExcerpt(d.excerpt());
        r.setContentJson(d.content().json());
        r.setContentText(d.content().text());
        r.setSearchText(BlogContentValidator.searchText(d.title(), d.excerpt(), d.content().text()));
        r.setReadingTime(d.content().readingTime());
        r.setCategoryId(d.categoryId());
        r.setCoverMediaId(d.coverMediaId());
        r.setCoverAlt(d.coverAlt());
        r.setCoverCaption(d.coverCaption());
        r.setSeoTitle(d.seoTitle());
        r.setSeoDescription(d.seoDescription());
        r.setFeaturedRequested(d.featuredRequested());
    }

    private BlogRevision newRevision(BlogPost post, BlogActor actor, Draft draft) {
        BlogRevision revision = new BlogRevision();
        revision.setPostId(post.getId());
        revision.setVersionNumber(revisions.maxVersion(post.getId()) + 1);
        revision.setStatus(RevisionStatus.DRAFT);
        revision.setCreatedBy(actor.userId());
        apply(revision, draft);
        revision = revisions.save(revision);
        saveLinks(revision.getId(), draft.tagIds(), draft.eventIds());
        return revision;
    }

    private void saveLinks(String revisionId, List<String> tagIds, List<String> eventIds) {
        revisionTags.saveAll(tagIds.stream().map(t -> new RevisionTag(revisionId, t)).toList());
        List<RevisionEvent> links = new ArrayList<>();
        for (int i = 0; i < eventIds.size(); i++) links.add(new RevisionEvent(revisionId, eventIds.get(i), i));
        revisionEvents.saveAll(links);
    }

    private boolean replaceLinks(String revisionId, List<String> tagIds, List<String> eventIds) {
        boolean changed = false;
        List<String> currentTags = revisionTags.findByRevisionId(revisionId).stream().map(RevisionTag::getTagId).sorted().toList();
        if (!currentTags.equals(tagIds.stream().sorted().toList())) {
            revisionTags.deleteByRevisionId(revisionId);
            revisionTags.flush();
            revisionTags.saveAll(tagIds.stream().map(t -> new RevisionTag(revisionId, t)).toList());
            changed = true;
        }
        List<String> currentEvents = revisionEvents.findByRevisionIdInOrderByDisplayOrderAsc(List.of(revisionId)).stream()
                .map(RevisionEvent::getEventId).toList();
        if (!currentEvents.equals(eventIds)) {
            revisionEvents.deleteByRevisionId(revisionId);
            revisionEvents.flush();
            List<RevisionEvent> links = new ArrayList<>();
            for (int i = 0; i < eventIds.size(); i++) links.add(new RevisionEvent(revisionId, eventIds.get(i), i));
            revisionEvents.saveAll(links);
            changed = true;
        }
        return changed;
    }

    private void requireEventsExist(List<String> eventIds) {
        Set<String> existing = visibility.existingIds(eventIds);
        if (existing.size() != eventIds.size()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_EVENT_NOT_FOUND");
    }

    private String resolveOrganizerProfileId(BlogActor actor, List<String> eventIds,
                                             String requestedProfileId, String currentProfileId) {
        Set<String> manageable = authorization.manageableOrganizerIds(actor);
        Set<String> linked = eventIds.isEmpty() ? Set.of() : eventRepository.findByIdInWithOrganizers(eventIds).stream()
                .map(OrganizerAccessService::resolvePrimaryOrganizerId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (requestedProfileId != null && !requestedProfileId.isBlank()) {
            String selected = requestedProfileId.trim();
            if (Objects.equals(selected, currentProfileId)
                    || (manageable.contains(selected)
                    && (linked.isEmpty() || linked.contains(selected) || manageable.containsAll(linked)))
                    || (linked.size() == 1 && linked.contains(selected))) return selected;
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", "invalid organizerProfileId");
        }
        if (currentProfileId != null) return currentProfileId;
        if (linked.size() == 1) return linked.iterator().next();
        if (eventIds.isEmpty() && manageable.size() == 1) return manageable.iterator().next();
        return null;
    }

    private static Set<String> mediaIds(Draft d) {
        Set<String> ids = new LinkedHashSet<>(d.content().mediaIds());
        if (d.coverMediaId() != null) ids.add(d.coverMediaId());
        return ids;
    }

    private Set<String> allMedia(BlogRevision revision, Analysis analysis) {
        Set<String> ids = new LinkedHashSet<>(analysis.mediaIds());
        if (revision.getCoverMediaId() != null) ids.add(revision.getCoverMediaId());
        return ids;
    }

    private static Set<String> uploaders(BlogActor actor, String organizerId) {
        Set<String> set = new HashSet<>();
        set.add(actor.userId());
        if (organizerId != null) set.add(organizerId);
        return set;
    }

    private static List<String> distinct(List<String> values, int max, String field) {
        List<String> clean = values.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).distinct()
                .collect(Collectors.toList());
        if (clean.size() > max) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", field + " accepts at most " + max + " values");
        if (clean.stream().anyMatch(s -> s.length() > 64)) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", field + " has an invalid id");
        return clean;
    }

    private String uniqueSlug(String title) {
        String base = BlogSlugs.slugify(title);
        String slug = base;
        while (posts.existsBySlug(slug)) slug = base + "-" + UUID.randomUUID().toString().substring(0, 6);
        return slug;
    }

    private void log(BlogPost post, String revisionId, Action action, String previous, String next, BlogActor actor, String reason) {
        logs.save(logEntry(post, revisionId, action, previous, next, actor, reason));
    }

    private ModerationLog logEntry(BlogPost post, String revisionId, Action action, String previous, String next, BlogActor actor, String reason) {
        ModerationLog entry = new ModerationLog();
        entry.setPostId(post.getId());
        entry.setRevisionId(revisionId);
        entry.setAction(action);
        entry.setPreviousStatus(previous);
        entry.setNewStatus(next);
        entry.setPerformedBy(actor.userId());
        entry.setReason(reason);
        return entry;
    }

    private void emit(BlogDomainEvent.Type type, BlogPost post, String revisionId, BlogActor actor, String reason) {
        publisher.publishEvent(new BlogDomainEvent(type, post.getId(), post.getSlug(), revisionId, actor.userId(), post.getOrganizerId(),
                post.getAuthorType().name(), reason, LocalDateTime.now()));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static BlogException conflict(String code, String detail) {
        return new BlogException(HttpStatus.CONFLICT, code, detail);
    }

    private static BlogException forbidden(String code) {
        return new BlogException(HttpStatus.FORBIDDEN, code);
    }

    private static BlogException notFound(String code) {
        return new BlogException(HttpStatus.NOT_FOUND, code);
    }
}
