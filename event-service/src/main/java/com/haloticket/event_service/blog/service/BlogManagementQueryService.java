package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionRisk;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import com.haloticket.event_service.blog.repository.BlogModerationLogRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.blog.service.BlogAssembler.Loaded;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

import static com.haloticket.event_service.blog.service.BlogPostSpecs.*;

/** Luồng đọc của API quản trị (BTC và Admin). Không bao giờ lộ bản nháp ngoài phạm vi phân quyền. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogManagementQueryService {
    private static final Map<String, String> SORTS = Map.of("updated", "updatedAt", "created", "createdAt", "published", "publishedAt", "views", "viewCount");

    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final BlogModerationLogRepository logs;
    private final BlogAuthorization authorization;
    private final BlogAssembler assembler;
    private final UserInternalServiceClient userInternalClient;
    private final BlogRiskService risk;

    @PersistenceContext
    private EntityManager em;

    /** Filters shared by both management lists. */
    public record Filter(String q, PostStatus status, RevisionStatus revisionStatus, String categoryId, String eventId, String sort,
                         String direction, AuthorType authorType, String organizerId, LocalDate fromDate, LocalDate toDate,
                         RiskLevel riskLevel, RiskStatus riskStatus) {
        public Filter(String q, PostStatus status, RevisionStatus revisionStatus, String categoryId, String eventId,
                      String sort, String direction, AuthorType authorType, String organizerId, LocalDate fromDate, LocalDate toDate) {
            this(q, status, revisionStatus, categoryId, eventId, sort, direction, authorType, organizerId, fromDate, toDate, null, null);
        }
    }

    public enum ModerationRequestType { NEW_POST, EDIT }

    public record ModerationFilter(String q, String categoryId, ModerationRequestType requestType, String sort, String direction,
                                   LocalDate fromDate, LocalDate toDate, RiskLevel riskLevel, RiskStatus riskStatus) {}

    // ----- organizer ---------------------------------------------------------------------------------------------------------

    public SpringPage<ManagePost> organizerList(BlogActor actor, Filter filter, int page, int size) {
        return list(organizerSpec(actor).and(filters(filter)), filter, page, size, false);
    }

    public Stats organizerStats(BlogActor actor) {
        return stats(organizerSpec(actor));
    }

    public ManagePost organizerGet(BlogActor actor, String id) {
        BlogPost post = find(id);
        authorization.requireVisible(post, actor);
        return assembler.manage(post, true);
    }

    public List<Revision> organizerRevisions(BlogActor actor, String id) {
        BlogPost post = find(id);
        authorization.requireVisible(post, actor);
        return revisionList(post);
    }

    public List<AuditEntry> organizerAudit(BlogActor actor, String id) {
        BlogPost post = find(id);
        authorization.requireVisible(post, actor);
        return audit(post, false);
    }

    private Specification<BlogPost> organizerSpec(BlogActor actor) {
        return notDeleted().and(authorType(AuthorType.ORGANIZER)).and(organizerScope(actor.userId(), authorization.manageableEventIds(actor), authorization.manageableOrganizerIds(actor)));
    }

    // ----- admin -------------------------------------------------------------------------------------------------------------

    public SpringPage<ManagePost> adminList(Filter filter, int page, int size) {
        Specification<BlogPost> matches = notDeleted().and(filters(filter));
        boolean byRisk = "risk".equalsIgnoreCase(filter.sort());
        if (byRisk || filter.riskLevel() != null || filter.riskStatus() != null) {
            matches = matches.and((post, query, cb) -> {
                boolean orderByRisk = byRisk && query.getResultType() != Long.class;
                if (!orderByRisk && filter.riskLevel() == null && filter.riskStatus() == null) return cb.conjunction();
                var submitted = post.join(BlogRevision.class, JoinType.LEFT);
                submitted.on(cb.equal(submitted.get("id"), post.get("latestRevisionId")), cb.isNotNull(submitted.get("submittedAt")));
                var shownRevisionId = cb.<String>coalesce().value(submitted.get("id"))
                        .value(post.get("publishedRevisionId")).value(post.get("latestRevisionId"));
                var assessment = post.join(BlogRevisionRisk.class, JoinType.LEFT);
                assessment.on(cb.equal(assessment.get("revisionId"), shownRevisionId));
                if (orderByRisk) {
                    orderByRisk(query, cb, assessment, !"asc".equalsIgnoreCase(filter.direction()),
                            post.get("updatedAt"), post.get("id"));
                }
                return riskFilter(cb, assessment, filter.riskLevel(), filter.riskStatus());
            });
        }
        return list(matches, filter, page, size, true);
    }

    public Stats adminStats() {
        return stats(notDeleted());
    }

    public ManagePost adminGet(String id) {
        return withRisk(List.of(assembler.manage(find(id), true))).getFirst();
    }

    public List<Revision> adminRevisions(String id) {
        return revisionList(find(id));
    }

    public List<AuditEntry> adminAudit(String id) {
        return audit(find(id), true);
    }

    /** Pending revisions, oldest submission first by default ({@code direction=desc} reverses). */
    public SpringPage<ModerationItem> moderationQueue(ModerationFilter filter, int page, int size) {
        boolean descending = "desc".equalsIgnoreCase(filter.direction());
        boolean byRisk = "risk".equalsIgnoreCase(filter.sort());
        Sort timeSort = descending ? Sort.by("submittedAt").descending() : Sort.by("submittedAt").ascending();
        Specification<BlogRevision> matches = (revision, query, cb) -> {
            var postQuery = query.subquery(String.class);
            var post = postQuery.from(BlogPost.class);
            List<Predicate> matchingPost = new ArrayList<>(List.of(
                    cb.equal(post.get("id"), revision.get("postId")),
                    cb.equal(post.get("latestRevisionId"), revision.get("id")),
                    cb.isNull(post.get("deletedAt"))));
            if (filter.requestType() != null) {
                matchingPost.add(filter.requestType() == ModerationRequestType.EDIT
                        ? cb.isNotNull(post.get("publishedRevisionId")) : cb.isNull(post.get("publishedRevisionId")));
            }
            postQuery.select(post.get("id")).where(matchingPost.toArray(Predicate[]::new));
            List<Predicate> matchingRevision = new ArrayList<>(List.of(
                    cb.equal(revision.get("status"), RevisionStatus.PENDING_REVIEW), cb.exists(postQuery),
                    text(filter.q()).build(cb, query, revision)));
            if (filter.categoryId() != null && !filter.categoryId().isBlank()) {
                matchingRevision.add(category(filter.categoryId()).build(cb, query, revision));
            }
            if (filter.fromDate() != null) {
                matchingRevision.add(cb.greaterThanOrEqualTo(revision.get("submittedAt"), filter.fromDate().atStartOfDay()));
            }
            if (filter.toDate() != null) {
                matchingRevision.add(cb.lessThan(revision.get("submittedAt"), filter.toDate().plusDays(1).atStartOfDay()));
            }
            boolean orderByRisk = byRisk && query.getResultType() != Long.class;
            if (orderByRisk || filter.riskLevel() != null || filter.riskStatus() != null) {
                var assessment = revision.join(BlogRevisionRisk.class, JoinType.LEFT);
                assessment.on(cb.equal(assessment.get("revisionId"), revision.get("id")));
                matchingRevision.add(riskFilter(cb, assessment, filter.riskLevel(), filter.riskStatus()));
                if (orderByRisk) {
                    orderByRisk(query, cb, assessment, descending, revision.get("submittedAt"), revision.get("id"));
                }
            }
            return cb.and(matchingRevision.toArray(Predicate[]::new));
        };
        Page<BlogRevision> pending = revisions.findAll(matches,
                byRisk ? PageRequest.of(page, size) : PageRequest.of(page, size, timeSort.and(Sort.by("id"))));
        Map<String, BlogPost> postById = posts.findAllById(pending.getContent().stream().map(BlogRevision::getPostId).toList()).stream()
                .collect(Collectors.toMap(BlogPost::getId, p -> p));
        Map<String, Loaded> loaded = assembler.load(pending.getContent().stream().map(BlogRevision::getId).toList());
        var summaries = risk.summaries(loaded.keySet());
        var organizers = assembler.organizersByPost(List.copyOf(postById.values()), loaded);
        List<ModerationItem> items = new ArrayList<>();
        for (BlogRevision r : pending.getContent()) {
            BlogPost p = postById.get(r.getPostId());
            Loaded l = loaded.get(r.getId());
            if (p == null || p.getDeletedAt() != null) continue;
            items.add(new ModerationItem(r.getId(), p.getId(), p.getSlug(), r.getVersionNumber(), r.getVersion(), r.getTitle(), r.getExcerpt(),
                    r.getCoverMediaId(), r.getCategoryId(), p.getAuthorId(), p.getOrganizerId(), l == null ? List.of() : l.eventIds(),
                    BlogAssembler.toUtc(r.getSubmittedAt()), p.getPublishedRevisionId() == null ? "NEW_POST" : "EDIT",
                    p.getStatus().name(), assembler.author(p, organizers).name(), r.getFeaturedRequested(),
                    summaries.getOrDefault(r.getId(), RiskSummary.unscored(r.getId()))));
        }
        return new SpringPage<>(items, pending.getTotalElements(), pending.getTotalPages(), pending.getSize(), pending.getNumber(),
                items.size(), pending.isFirst(), pending.isLast(), items.isEmpty());
    }

    /** Trả về phiên bản chờ duyệt (hoặc đã xử lý) cùng phiên bản đang xuất bản, lịch sử kiểm duyệt và URL media ngắn hạn. */
    public ModerationDetail moderationDetail(String revisionId) {
        BlogRevision revision = revisions.findById(revisionId).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_REVISION_NOT_FOUND"));
        BlogPost post = find(revision.getPostId());
        Loaded targetLoaded = assembler.loadOne(revisionId);
        Loaded publishedLoaded = post.getPublishedRevisionId() == null || post.getPublishedRevisionId().equals(revisionId) ? null
                : assembler.loadOne(post.getPublishedRevisionId());
        Revision published = publishedLoaded == null ? null : assembler.revision(publishedLoaded, true);
        Map<String, String> signedMedia = assembler.managementMediaForRevisions(targetLoaded, publishedLoaded);
        String senderId = revision.getCreatedBy() != null && !revision.getCreatedBy().isBlank()
                ? revision.getCreatedBy() : post.getAuthorId();
        return new ModerationDetail(withRisk(List.of(assembler.manage(post, false))).getFirst(), assembler.revision(targetLoaded, true), published,
                audit(post, true), signedMedia, resolveUserName(senderId));
    }

    private String resolveUserName(String userId) {
        if (userId == null || userId.isBlank()) return null;
        try {
            InternalUserResponse user = userInternalClient.getUserById(userId);
            if (user == null) return null;
            if (user.getFullName() != null && !user.getFullName().isBlank()) return user.getFullName().trim();
            if (user.getEmail() != null && !user.getEmail().isBlank()) return user.getEmail().trim();
        } catch (Exception ignored) {
            // Giữ null khi user-service không khả dụng để không chặn màn kiểm duyệt.
        }
        return null;
    }

    // ----- shared ---------------------------------------------------------------------------------------------------------

    private BlogPost find(String id) {
        BlogPost post = posts.findById(id).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND"));
        if (post.getDeletedAt() != null) throw new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND");
        return post;
    }

    private SpringPage<ManagePost> list(Specification<BlogPost> spec, Filter filter, int page, int size, boolean admin) {
        String property = SORTS.getOrDefault(filter.sort() == null ? "updated" : filter.sort(), "updatedAt");
        Sort sort = "asc".equalsIgnoreCase(filter.direction()) ? Sort.by(property).ascending() : Sort.by(property).descending();
        Page<BlogPost> result;
        if ("title".equals(filter.sort())) {
            boolean ascending = "asc".equalsIgnoreCase(filter.direction());
            Specification<BlogPost> byTitle = (root, query, cb) -> {
                if (query.getResultType() != Long.class) {
                    var title = query.subquery(String.class);
                    var revision = title.from(BlogRevision.class);
                    title.select(cb.lower(revision.get("title"))).where(cb.equal(revision.get("id"), root.get("latestRevisionId")));
                    query.orderBy(ascending ? cb.asc(title) : cb.desc(title), cb.asc(root.get("id")));
                }
                return cb.conjunction();
            };
            result = posts.findAll(spec.and(byTitle), PageRequest.of(page, size));
        } else if (admin && "risk".equalsIgnoreCase(filter.sort())) {
            result = posts.findAll(spec, PageRequest.of(page, size));
        } else {
            result = posts.findAll(spec, PageRequest.of(page, size, sort.and(Sort.by("id"))));
        }
        List<ManagePost> content = assembler.manage(result.getContent(), false);
        if (admin) content = withRisk(content);
        return new SpringPage<>(content, result.getTotalElements(), result.getTotalPages(), result.getSize(), result.getNumber(),
                content.size(), result.isFirst(), result.isLast(), content.isEmpty());
    }

    private List<ManagePost> withRisk(List<ManagePost> posts) {
        Map<String, RiskSummary> summaries = risk.summaries(posts.stream().map(BlogManagementQueryService::riskRevisionId)
                .filter(Objects::nonNull).toList());
        return posts.stream().map(post -> {
            String revisionId = riskRevisionId(post);
            return revisionId == null ? post : post.withRisk(summaries.getOrDefault(revisionId, RiskSummary.unscored(revisionId)));
        }).toList();
    }

    private static String riskRevisionId(ManagePost post) {
        Revision latest = post.latestRevision();
        if (latest != null && latest.submittedAt() != null) return latest.id();
        if (post.publishedRevisionId() != null) return post.publishedRevisionId();
        return latest == null ? null : latest.id();
    }

    private static void orderByRisk(CriteriaQuery<?> query, CriteriaBuilder cb, Path<BlogRevisionRisk> assessment,
                                    boolean descending, Expression<?> date, Expression<?> id) {
        var score = assessment.<Integer>get("riskScore");
        var nullsLast = cb.<Integer>selectCase().when(cb.isNull(score), 1).otherwise(0);
        query.orderBy(cb.asc(nullsLast), descending ? cb.desc(score) : cb.asc(score),
                descending ? cb.desc(date) : cb.asc(date), cb.asc(id));
    }

    private static Predicate riskFilter(CriteriaBuilder cb, Path<BlogRevisionRisk> assessment, RiskLevel level, RiskStatus status) {
        Predicate matchLevel = level == null ? cb.conjunction() : cb.equal(assessment.get("riskLevel"), level);
        if (status == null) return matchLevel;
        Predicate matchStatus = status == RiskStatus.UNSCORED
                ? cb.isNull(assessment.get("revisionId")) : cb.equal(assessment.get("status"), status);
        return cb.and(matchLevel, matchStatus);
    }

    private Specification<BlogPost> filters(Filter f) {
        Specification<BlogPost> spec = (root, query, cb) -> cb.conjunction();
        if (f.status() != null) spec = spec.and(status(f.status()));
        if (f.authorType() != null) spec = spec.and(authorType(f.authorType()));
        if (f.organizerId() != null && !f.organizerId().isBlank()) spec = spec.and(organizer(f.organizerId()));
        if (f.eventId() != null && !f.eventId().isBlank()) spec = spec.and(linkedToEvent(f.eventId()));
        if (f.fromDate() != null || f.toDate() != null) spec = spec.and(updatedBetween(f.fromDate(), f.toDate()));
        List<RevisionFilter> onLatest = new ArrayList<>();
        if (f.q() != null && !f.q().isBlank()) onLatest.add(text(f.q()));
        if (f.categoryId() != null && !f.categoryId().isBlank()) onLatest.add(category(f.categoryId()));
        if (f.revisionStatus() != null) onLatest.add(BlogPostSpecs.status(f.revisionStatus()));
        if (!onLatest.isEmpty()) spec = spec.and(latestRevision(allOf(onLatest)));
        return spec;
    }

    private Stats stats(Specification<BlogPost> scope) {
        long total = posts.count(scope);
        long published = posts.count(scope.and(status(PostStatus.PUBLISHED)));
        long unpublished = posts.count(scope.and(status(PostStatus.UNPUBLISHED)));
        long draft = posts.count(scope.and(status(PostStatus.DRAFT)));
        long pending = posts.count(scope.and(latestRevision(BlogPostSpecs.status(RevisionStatus.PENDING_REVIEW))));
        long rejected = posts.count(scope.and(latestRevision(BlogPostSpecs.status(RevisionStatus.REJECTED))));
        return new Stats(total, published, pending, draft, rejected, unpublished, sumViews(scope));
    }

    private long sumViews(Specification<BlogPost> spec) {
        CriteriaBuilder cb = em.getCriteriaBuilder();
        CriteriaQuery<Long> query = cb.createQuery(Long.class);
        Root<BlogPost> root = query.from(BlogPost.class);
        Predicate where = spec.toPredicate(root, query, cb);
        query.select(cb.coalesce(cb.sum(root.<Long>get("viewCount")), 0L));
        if (where != null) query.where(where);
        return em.createQuery(query).getSingleResult();
    }

    private List<Revision> revisionList(BlogPost post) {
        List<String> ids = revisions.findByPostIdOrderByVersionNumberDesc(post.getId()).stream().map(BlogRevision::getId).toList();
        Map<String, Loaded> loaded = assembler.load(ids);
        return ids.stream().map(loaded::get).filter(Objects::nonNull).map(l -> assembler.revision(l, true)).toList();
    }

    private List<AuditEntry> audit(BlogPost post, boolean admin) {
        return logs.findByPostIdOrderByCreatedAtDesc(post.getId()).stream()
                .filter(log -> admin || !log.getAction().name().startsWith("RISK_"))
                .map(log -> assembler.audit(log, admin)).toList();
    }
}
