package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.CategoryAdmin;
import com.haloticket.event_service.blog.dto.BlogDtos.TagAdmin;
import com.haloticket.event_service.blog.dto.BlogDtos.Term;
import com.haloticket.event_service.blog.dto.BlogDtos.TermRequest;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import com.haloticket.event_service.blog.repository.BlogCategoryRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository.CategoryPostCount;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionTagRepository;
import com.haloticket.event_service.blog.repository.BlogTagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/** Quản trị danh mục và thẻ Blog dành cho Admin. */
@Service
@RequiredArgsConstructor
public class BlogTaxonomyService {
    private final BlogCategoryRepository categories;
    private final BlogPostRepository posts;
    private final BlogTagRepository tags;
    private final BlogRevisionRepository revisions;
    private final BlogRevisionTagRepository revisionTags;
    private final ApplicationEventPublisher publisher;
    private final BlogAuthorization authorization;

    @Transactional(readOnly = true)
    public List<CategoryAdmin> listCategories() {
        var counts = posts.countByLatestCategory().stream()
                .collect(Collectors.toMap(CategoryPostCount::getCategoryId, CategoryPostCount::getPostCount));
        return categories.findAllByOrderByDisplayOrderAscNameAsc().stream()
                .map(category -> admin(category, counts.getOrDefault(category.getId(), 0L))).toList();
    }

    @Transactional(readOnly = true)
    public List<Term> listTags() {
        return tags.findAllByOrderByNameAsc().stream().map(t -> new Term(t.getId(), t.getName(), t.getSlug())).toList();
    }

    @Transactional(readOnly = true)
    public List<TagAdmin> listTagsAdmin() {
        return tags.findAllByOrderByNameAsc().stream().map(BlogTaxonomyService::tagAdmin).toList();
    }

    @Transactional
    public CategoryAdmin createCategory(String actorId, TermRequest request) {
        String name = name(request.name(), 100);
        String slug = slug(request.slug(), name, 120);
        if (categories.findByNameIgnoreCase(name).isPresent() || categories.findBySlug(slug).isPresent()) throw duplicate();
        Category category = new Category();
        category.setName(name);
        category.setSlug(slug);
        category.setDescription(description(request.description()));
        category.setDisplayOrder(request.displayOrder() == null ? (int) categories.count() + 1 : request.displayOrder());
        category.setActive(request.active() == null || request.active());
        category = categories.save(category);
        changed(actorId);
        return admin(category, null);
    }

    @Transactional
    public CategoryAdmin updateCategory(String actorId, String id, TermRequest request) {
        Category category = categories.findById(id).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_CATEGORY_NOT_FOUND"));
        if (request.name() != null) {
            String name = name(request.name(), 100);
            categories.findByNameIgnoreCase(name).filter(other -> !other.getId().equals(id)).ifPresent(o -> { throw duplicate(); });
            category.setName(name);
        }
        if (request.slug() != null) {
            String slug = slug(request.slug(), category.getName(), 120);
            categories.findBySlug(slug).filter(other -> !other.getId().equals(id)).ifPresent(o -> { throw duplicate(); });
            category.setSlug(slug);
        }
        if (request.description() != null) category.setDescription(description(request.description()));
        if (request.displayOrder() != null) category.setDisplayOrder(request.displayOrder());
        if (request.active() != null) category.setActive(request.active());
        category = categories.save(category);
        changed(actorId);
        return admin(category, null);
    }

    /** Khóa danh mục theo ID rồi đổi vị trí trong cùng giao dịch. */
    @Transactional
    public List<CategoryAdmin> moveCategory(String actorId, String id, String direction) {
        int step = switch (direction) {
            case "up" -> -1;
            case "down" -> 1;
            default -> throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_FIELD_INVALID");
        };
        var ordered = new ArrayList<>(categories.findAllByOrderByIdAsc());
        ordered.sort(Comparator.comparingInt(Category::getDisplayOrder).thenComparing(Category::getName).thenComparing(Category::getId));
        int index = ordered.indexOf(ordered.stream().filter(item -> item.getId().equals(id)).findFirst()
                .orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_CATEGORY_NOT_FOUND")));
        int next = index + step;
        if (next >= 0 && next < ordered.size()) {
            Collections.swap(ordered, index, next);
            for (int i = 0; i < ordered.size(); i++) {
                ordered.get(i).setDisplayOrder(i + 1);
            }
            categories.flush();
            changed(actorId);
        }
        return listCategories();
    }

    @Transactional
    public void deleteCategory(String actorId, String id) {
        Category category = categories.findById(id).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_CATEGORY_NOT_FOUND"));
        revisions.detachCategory(id);
        categories.delete(category);
        changed(actorId);
    }

    @Transactional
    public TagAdmin createTagAdmin(String actorId, TermRequest request) {
        Tag tag = saveNewTag(actorId, request);
        return tagAdmin(tag);
    }

    @Transactional
    public Term createOrganizerTag(BlogActor actor, String requestedName) {
        if (!actor.eligibleOrganizer() && authorization.manageableEventIds(actor).isEmpty()) {
            throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_ORGANIZER_NOT_ELIGIBLE");
        }
        String name = name(requestedName, 60);
        String slug = slug(null, name, 80);
        Tag tag = tags.findBySlug(slug).or(() -> tags.findByNameIgnoreCase(name))
                .orElseGet(() -> saveNewTag(actor.userId(), new TermRequest(name, slug, null, null, null)));
        return new Term(tag.getId(), tag.getName(), tag.getSlug());
    }

    @Transactional
    public Term createTag(String actorId, TermRequest request) {
        Tag tag = saveNewTag(actorId, request);
        return new Term(tag.getId(), tag.getName(), tag.getSlug());
    }

    private Tag saveNewTag(String actorId, TermRequest request) {
        String name = name(request.name(), 60);
        String slug = slug(request.slug(), name, 80);
        if (tags.findByNameIgnoreCase(name).isPresent() || tags.findBySlug(slug).isPresent()) throw duplicate();
        Tag tag = new Tag();
        tag.setName(name);
        tag.setSlug(slug);
        tag = tags.save(tag);
        changed(actorId);
        return tag;
    }

    @Transactional
    public TagAdmin updateTagAdmin(String actorId, String id, TermRequest request) {
        Tag tag = saveUpdatedTag(actorId, id, request);
        return tagAdmin(tag);
    }

    @Transactional
    public Term updateTag(String actorId, String id, TermRequest request) {
        Tag tag = saveUpdatedTag(actorId, id, request);
        return new Term(tag.getId(), tag.getName(), tag.getSlug());
    }

    private Tag saveUpdatedTag(String actorId, String id, TermRequest request) {
        Tag tag = tags.findById(id).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_TAG_NOT_FOUND"));
        if (request.name() != null) {
            String name = name(request.name(), 60);
            tags.findByNameIgnoreCase(name).filter(other -> !other.getId().equals(id)).ifPresent(o -> { throw duplicate(); });
            tag.setName(name);
        }
        if (request.slug() != null) {
            String slug = slug(request.slug(), tag.getName(), 80);
            tags.findBySlug(slug).filter(other -> !other.getId().equals(id)).ifPresent(o -> { throw duplicate(); });
            tag.setSlug(slug);
        }
        tag = tags.save(tag);
        changed(actorId);
        return tag;
    }

    @Transactional
    public void deleteTag(String actorId, String id) {
        Tag tag = tags.findById(id).orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_TAG_NOT_FOUND"));
        revisions.bumpVersionForTag(id);
        revisionTags.detachTag(id);
        tags.delete(tag);
        changed(actorId);
    }

    private void changed(String actorId) {
        publisher.publishEvent(new BlogDomainEvent(BlogDomainEvent.Type.TAXONOMY_CHANGED, null, null, null, actorId, null, null, null,
                LocalDateTime.now()));
    }

    private static CategoryAdmin admin(Category c, Long postCount) {
        return new CategoryAdmin(c.getId(), c.getName(), c.getSlug(), c.getDescription(), c.getDisplayOrder(), c.isActive(), postCount, BlogAssembler.toUtc(c.getUpdatedAt()));
    }

    private static TagAdmin tagAdmin(Tag t) {
        return new TagAdmin(t.getId(), t.getName(), t.getSlug(), BlogAssembler.toUtc(t.getUpdatedAt()));
    }

    private static String name(String value, int max) {
        if (value == null || value.isBlank()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", "name is required");
        return BlogContentValidator.cleanPlain(value, max, "name");
    }

    private static String slug(String requested, String name, int max) {
        String slug = BlogSlugs.slugify(requested == null || requested.isBlank() ? name : requested);
        return slug.length() > max ? slug.substring(0, max) : slug;
    }

    private static String description(String value) {
        return value == null || value.isBlank() ? null : BlogContentValidator.cleanPlain(value, 500, "description");
    }

    private static BlogException duplicate() {
        return new BlogException(HttpStatus.CONFLICT, "BLOG_DUPLICATE_TERM", "a term with this name or slug already exists");
    }
}
