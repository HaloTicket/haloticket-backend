package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.Term;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionTag;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.shared.text.VietnameseText;
import jakarta.persistence.criteria.*;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/** Các khối dựng truy vấn Specification cho bài viết Blog (lọc tiêu đề/nội dung thông qua truy vấn con trên bảng phiên bản). */
public final class BlogPostSpecs {
    static final Term OTHER = new Term("__other__", "Khác", "__other__");

    private BlogPostSpecs() {}

    /** Dựng điều kiện lọc trên dòng phiên bản bên trong truy vấn con tương quan. */
    @FunctionalInterface
    interface RevisionFilter {
        Predicate build(CriteriaBuilder cb, CommonAbstractCriteria query, Root<BlogRevision> revision);
    }

    public static Specification<BlogPost> notDeleted() {
        return (root, query, cb) -> cb.isNull(root.get("deletedAt"));
    }

    public static Specification<BlogPost> authorType(AuthorType type) {
        return (root, query, cb) -> cb.equal(root.get("authorType"), type);
    }

    public static Specification<BlogPost> status(PostStatus status) {
        return (root, query, cb) -> cb.equal(root.get("status"), status);
    }

    public static Specification<BlogPost> organizer(String organizerId) {
        return (root, query, cb) -> cb.equal(root.get("organizerId"), organizerId);
    }

    public static Specification<BlogPost> updatedBetween(LocalDate fromDate, LocalDate toDate) {
        return (root, query, cb) -> {
            List<Predicate> bounds = new ArrayList<>();
            if (fromDate != null) bounds.add(cb.greaterThanOrEqualTo(root.get("updatedAt"), fromDate.atStartOfDay()));
            if (toDate != null) bounds.add(cb.lessThan(root.get("updatedAt"), toDate.plusDays(1).atStartOfDay()));
            return bounds.isEmpty() ? cb.conjunction() : cb.and(bounds.toArray(Predicate[]::new));
        };
    }

    public static Specification<BlogPost> featuredOnly() {
        return (root, query, cb) -> cb.isTrue(root.get("featured"));
    }

    /** Posts customers may read: PUBLISHED, not deleted, with a published revision. */
    public static Specification<BlogPost> published() {
        return (root, query, cb) -> cb.and(cb.equal(root.get("status"), PostStatus.PUBLISHED), cb.isNull(root.get("deletedAt")),
                cb.isNotNull(root.get("publishedRevisionId")));
    }

    public static Specification<BlogPost> excluding(String postId) {
        return (root, query, cb) -> cb.notEqual(root.get("id"), postId);
    }

    /** Posts whose latest revision satisfies the filter. */
    public static Specification<BlogPost> latestRevision(RevisionFilter filter) {
        return pointer("latestRevisionId", filter);
    }

    /** Posts whose published revision satisfies the filter. */
    public static Specification<BlogPost> publishedRevision(RevisionFilter filter) {
        return pointer("publishedRevisionId", filter);
    }

    private static Specification<BlogPost> pointer(String field, RevisionFilter filter) {
        return (root, query, cb) -> {
            Subquery<String> sub = query.subquery(String.class);
            Root<BlogRevision> revision = sub.from(BlogRevision.class);
            sub.select(revision.get("id")).where(cb.equal(revision.get("id"), root.get(field)), filter.build(cb, sub, revision));
            return cb.exists(sub);
        };
    }

    public static RevisionFilter text(String q) {
        List<String> tokens = tokens(q);
        return (cb, sub, revision) -> {
            List<Predicate> all = new ArrayList<>();
            for (String token : tokens) {
                all.add(cb.like(revision.get("searchText"), "%" + VietnameseText.escapeLike(token) + "%", '\\'));
            }
            return cb.and(all.toArray(new Predicate[0]));
        };
    }

    public static RevisionFilter category(String categoryId) {
        if (OTHER.id().equals(categoryId)) return (cb, sub, revision) -> cb.isNull(revision.get("categoryId"));
        return (cb, sub, revision) -> cb.equal(revision.get("categoryId"), categoryId);
    }

    public static RevisionFilter status(RevisionStatus status) {
        return (cb, sub, revision) -> cb.equal(revision.get("status"), status);
    }

    public static RevisionFilter tag(String tagId) {
        return (cb, sub, revision) -> {
            Subquery<String> tags = sub.subquery(String.class);
            Root<RevisionTag> link = tags.from(RevisionTag.class);
            Predicate attached = cb.equal(link.get("revisionId"), revision.get("id"));
            tags.select(link.get("id"));
            if (OTHER.id().equals(tagId)) {
                tags.where(attached);
                return cb.not(cb.exists(tags));
            }
            tags.where(attached, cb.equal(link.get("tagId"), tagId));
            return cb.exists(tags);
        };
    }

    public static RevisionFilter anyOf(RevisionFilter... filters) {
        return (cb, sub, revision) -> cb.or(Arrays.stream(filters).map(f -> f.build(cb, sub, revision)).toArray(Predicate[]::new));
    }

    public static RevisionFilter allOf(List<RevisionFilter> filters) {
        return (cb, sub, revision) -> cb.and(filters.stream().map(f -> f.build(cb, sub, revision)).toArray(Predicate[]::new));
    }

    /** Posts linked (latest or published revision) to the event. */
    public static Specification<BlogPost> linkedToEvent(String eventId) {
        return (root, query, cb) -> link(root, query, cb, eventId, null);
    }

    /**
     * Posts the organizer-side caller may list: their own posts, plus posts whose whole event scope lies inside the events they may manage.
     */
    public static Specification<BlogPost> organizerScope(String userId, Collection<String> manageable, Collection<String> organizerIds) {
        return (root, query, cb) -> {
            Predicate owner = organizerIds.isEmpty() ? cb.disjunction() : cb.or(
                    root.get("organizerProfileId").in(organizerIds),
                    cb.and(cb.isNull(root.get("organizerProfileId")), cb.equal(root.get("organizerId"), userId)));
            if (manageable.isEmpty()) return owner;
            Predicate anyLink = link(root, query, cb, null, null);
            Predicate outside = link(root, query, cb, null, manageable);
            return cb.or(owner, cb.and(anyLink, cb.not(outside)));
        };
    }

    private static Predicate link(Root<BlogPost> root, CriteriaQuery<?> query, CriteriaBuilder cb, String eventId,
                                  Collection<String> notIn) {
        Subquery<String> sub = query.subquery(String.class);
        Root<RevisionEvent> link = sub.from(RevisionEvent.class);
        List<Predicate> where = new ArrayList<>();
        where.add(cb.or(cb.equal(link.get("revisionId"), root.get("latestRevisionId")),
                cb.equal(link.get("revisionId"), root.get("publishedRevisionId"))));
        if (eventId != null) where.add(cb.equal(link.get("eventId"), eventId));
        if (notIn != null) where.add(cb.not(link.get("eventId").in(notIn)));
        sub.select(link.get("id")).where(where.toArray(new Predicate[0]));
        return cb.exists(sub);
    }

    private static List<String> tokens(String q) {
        if (q == null || q.isBlank()) return List.of();
        return Arrays.stream(VietnameseText.fold(q.length() > 100 ? q.substring(0, 100) : q).trim().split("\\s+"))
                .filter(t -> !t.isEmpty()).limit(6).toList();
    }
}
