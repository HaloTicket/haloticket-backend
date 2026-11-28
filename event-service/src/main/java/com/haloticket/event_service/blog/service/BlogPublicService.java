package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.repository.BlogCategoryRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository.PublishedGate;
import com.haloticket.event_service.blog.repository.BlogTagRepository;
import com.haloticket.event_service.blog.service.BlogPublicCache.CachedDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Stream;

import static com.haloticket.event_service.blog.service.BlogPostSpecs.*;

/**
 * Luồng đọc công khai (không cần đăng nhập) dùng Cache-Aside trên Redis kết hợp cổng kiểm tra hiển thị từ PostgreSQL.
 * Chỉ phục vụ {@code publishedRevisionId} của bài viết có trạng thái {@code PUBLISHED}; bản nháp, chờ duyệt, bị từ chối,
 * đã ngừng công khai hoặc lưu trữ luôn trả 404 và không bao giờ lộ lý do từ chối hay lịch sử kiểm duyệt.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPublicService {
    public static final int MAX_SIZE = 50;
    private static final int FEATURED_LIMIT = 3;
    private static final int SIDEBAR_LIMIT = 5;
    private static final int RELATED_LIMIT = 3;
    private static final int RELATED_EVENTS_LIMIT = 12;

    private final BlogPostRepository posts;
    private final BlogCategoryRepository categories;
    private final BlogTagRepository tags;
    private final BlogAssembler assembler;
    private final BlogPublicCache cache;

    public List<Term> categories() {
        return withOther(cache.getOrLoadCategories(() ->
                categories.findByActiveTrueOrderByDisplayOrderAscNameAsc().stream().map(assembler::term).toList()));
    }

    public List<Term> tags() {
        return withOther(cache.getOrLoadTags(() ->
                tags.findAllByOrderByNameAsc().stream().map(assembler::term).toList()));
    }

    private List<Term> withOther(List<Term> terms) {
        return Stream.concat(terms.stream(), Stream.of(OTHER)).toList();
    }

    public List<PostSummary> featured() {
        return cache.getOrLoadFeatured(() -> assembler.summaries(posts.findAll(published().and(featuredOnly()),
                PageRequest.of(0, FEATURED_LIMIT,
                        Sort.by(Sort.Order.asc("featuredOrder").nullsLast(),
                                Sort.Order.desc("updatedAt"), Sort.Order.desc("publishedAt"), Sort.Order.desc("id")))).getContent()));
    }

    /**
     * Danh sách bài viết công khai phân trang. {@code category} và {@code tag} nhận slug hoặc id; giá trị không tồn tại trả rỗng.
     * {@code featured} luôn chứa tối đa 3 bài nổi bật do Admin đánh dấu; {@code relatedEventIds} chỉ gồm các sự kiện công khai.
     */
    public PostList list(String q, String category, String tag, String sort, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_SIZE);
        int safePage = Math.max(page, 0);
        String normalizedSort = sort == null || sort.isBlank() ? "latest" : sort;
        Sort order = switch (normalizedSort) {
            case "latest" -> Sort.by(Sort.Order.desc("publishedAt"), Sort.Order.desc("id"));
            case "oldest" -> Sort.by(Sort.Order.asc("publishedAt"), Sort.Order.asc("id"));
            case "popular" -> Sort.by(Sort.Order.desc("viewCount"), Sort.Order.desc("publishedAt"), Sort.Order.desc("id"));
            default -> throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_SORT_INVALID", "sort phải là latest, oldest hoặc popular");
        };
        return cache.getOrLoadList(q, category, tag, normalizedSort, safePage, safeSize, () ->
                loadListFromDb(q, category, tag, order, safePage, safeSize));
    }

    private PostList loadListFromDb(String q, String category, String tag, Sort order, int safePage, int safeSize) {
        Specification<BlogPost> spec = published();
        List<RevisionFilter> filters = new ArrayList<>();
        if (q != null && !q.isBlank()) filters.add(text(q));
        if (category != null && !category.isBlank()) {
            String key = category.trim();
            Optional<String> categoryId = OTHER.id().equals(key) ? Optional.of(key)
                    : categories.findBySlug(key).or(() -> categories.findById(key)).map(Category::getId);
            if (categoryId.isEmpty()) return empty(safePage, safeSize);
            filters.add(category(categoryId.get()));
        }
        if (tag != null && !tag.isBlank()) {
            String key = tag.trim();
            Optional<String> tagId = OTHER.id().equals(key) ? Optional.of(key)
                    : tags.findBySlug(key).or(() -> tags.findById(key)).map(Tag::getId);
            if (tagId.isEmpty()) return empty(safePage, safeSize);
            filters.add(tag(tagId.get()));
        }
        if (!filters.isEmpty()) spec = spec.and(publishedRevision(allOf(filters)));
        Page<BlogPost> result = posts.findAll(spec, PageRequest.of(safePage, safeSize, order));
        List<PostSummary> summaries = assembler.summaries(result.getContent());
        List<PostSummary> featuredList = featured();
        Set<String> events = new LinkedHashSet<>();
        featuredList.forEach(p -> events.addAll(p.relatedEventIds()));
        summaries.forEach(p -> events.addAll(p.relatedEventIds()));
        return new PostList(summaries, featuredList, events.stream().limit(RELATED_EVENTS_LIMIT).toList(), result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages(), result.hasNext());
    }

    /**
     * Chi tiết một bài viết đã xuất bản theo slug ổn định, kèm bài liên quan và bài phổ biến.
     * Luôn đi qua cổng kiểm tra hiển thị từ DB để bảo đảm bài đã ngừng công khai không bao giờ được trả từ cache cũ.
     */
    public PostDetail detail(String slug) {
        String normalizedSlug = slug == null ? "" : slug.trim().toLowerCase(Locale.ROOT);
        PublishedGate gate = posts.findPublishedGateBySlug(normalizedSlug).orElse(null);
        if (gate == null) {
            cache.evictDetail(normalizedSlug);
            throw new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND");
        }
        Optional<CachedDetail> cached = cache.getDetail(normalizedSlug);
        if (cached.isPresent() && gate.getPublishedRevisionId().equals(cached.get().publishedRevisionId())) {
            PostDetail d = cached.get().detail();
            if (d.viewCount() == gate.getViewCount()) {
                return d;
            }
            return new PostDetail(d.id(), d.slug(), d.title(), d.excerpt(), d.thumbnail(), d.coverImage(), d.category(),
                    d.author(), d.tags(), d.publishedAt(), d.readingTime(), gate.getViewCount(), d.isFeatured(),
                    d.relatedEventIds(), d.content(), d.media(), d.coverAlt(), d.coverCaption(), d.updatedAt(),
                    d.seoTitle(), d.seoDescription(), d.relatedPosts(), d.popularPosts());
        }

        BlogPost post = posts.findBySlug(normalizedSlug)
                .filter(p -> p.getDeletedAt() == null && p.getStatus() == PostStatus.PUBLISHED && p.getPublishedRevisionId() != null)
                .orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND"));
        var published = assembler.loadOne(post.getPublishedRevisionId());
        List<RevisionFilter> similar = new ArrayList<>();
        if (published.revision().getCategoryId() != null) similar.add(category(published.revision().getCategoryId()));
        published.tagIds().forEach(t -> similar.add(tag(t)));
        List<PostSummary> related = similar.isEmpty() ? List.of() : assembler.summaries(posts.findAll(
                published().and(excluding(post.getId())).and(publishedRevision(anyOf(similar.toArray(new RevisionFilter[0])))),
                PageRequest.of(0, RELATED_LIMIT, Sort.by(Sort.Order.desc("publishedAt"), Sort.Order.desc("id")))).getContent());
        List<PostSummary> popular = assembler.summaries(posts.findAll(published().and(excluding(post.getId())),
                PageRequest.of(0, SIDEBAR_LIMIT, Sort.by(Sort.Order.desc("viewCount"), Sort.Order.desc("publishedAt"), Sort.Order.desc("id")))).getContent());
        PostDetail detail = assembler.detail(post, related, popular);
        cache.putDetail(normalizedSlug, post.getPublishedRevisionId(), detail);
        return detail;
    }

    private static PostList empty(int page, int size) {
        return new PostList(List.of(), List.of(), List.of(), page, size, 0, 0, false);
    }
}
