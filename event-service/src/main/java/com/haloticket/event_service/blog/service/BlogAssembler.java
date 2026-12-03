package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.ModerationLog;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionTag;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/** Chuyển đổi hàng loạt thực thể Blog sang DTO để hạn chế truy vấn N+1 và chuẩn hóa mốc thời gian sang ISO-8601 UTC. */
@Component
@RequiredArgsConstructor
public class BlogAssembler {
    private static final String OFFICIAL_NAME = "HaloTicket";
    private static final String ORGANIZER_FALLBACK = "Ban tổ chức";

    private final BlogRevisionRepository revisions;
    private final BlogRevisionTagRepository revisionTags;
    private final BlogRevisionEventRepository revisionEvents;
    private final BlogCategoryRepository categories;
    private final BlogTagRepository tags;
    private final EventOrganizerRepository organizers;
    private final EventRepository eventRepository;
    private final BlogMediaService media;
    private final BlogEventVisibility visibility;
    private final BlogContentValidator validator;

    /** Phiên bản kèm danh sách tagId và eventId liên kết. */
    public record Loaded(BlogRevision revision, List<String> tagIds, List<String> eventIds) {}

    public static Instant toUtc(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    public Map<String, Loaded> load(Collection<String> revisionIds) {
        Set<String> ids = revisionIds.stream().filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        if (ids.isEmpty()) return Map.of();
        Map<String, List<String>> tagsByRevision = new HashMap<>();
        for (RevisionTag t : revisionTags.findByRevisionIdIn(ids)) {
            tagsByRevision.computeIfAbsent(t.getRevisionId(), k -> new ArrayList<>()).add(t.getTagId());
        }
        Map<String, List<String>> eventsByRevision = new HashMap<>();
        for (RevisionEvent e : revisionEvents.findByRevisionIdInOrderByDisplayOrderAsc(ids)) {
            eventsByRevision.computeIfAbsent(e.getRevisionId(), k -> new ArrayList<>()).add(e.getEventId());
        }
        Map<String, Loaded> result = new LinkedHashMap<>();
        for (BlogRevision r : revisions.findAllById(ids)) {
            result.put(r.getId(), new Loaded(r, tagsByRevision.getOrDefault(r.getId(), List.of()),
                    eventsByRevision.getOrDefault(r.getId(), List.of())));
        }
        return result;
    }

    public Loaded loadOne(String revisionId) {
        Loaded loaded = load(List.of(revisionId)).get(revisionId);
        if (loaded == null) throw new BlogException(org.springframework.http.HttpStatus.NOT_FOUND, "BLOG_REVISION_NOT_FOUND");
        return loaded;
    }

    public Revision revision(Loaded loaded, boolean withContent) {
        BlogRevision r = loaded.revision();
        return new Revision(r.getId(), r.getPostId(), r.getVersionNumber(), r.getVersion(), r.getStatus().name(), r.getTitle(),
                r.getExcerpt(), withContent ? validator.parse(r.getContentJson()) : null, r.getCategoryId(), loaded.tagIds(),
                loaded.eventIds(), r.getCoverMediaId(), r.getCoverAlt(), r.getCoverCaption(), r.getSeoTitle(), r.getSeoDescription(),
                r.getReadingTime(), r.getRejectionReason(), r.getCreatedBy(), toUtc(r.getSubmittedAt()), r.getReviewedBy(),
                toUtc(r.getReviewedAt()), toUtc(r.getCreatedAt()), toUtc(r.getUpdatedAt()), r.getFeaturedRequested());
    }

    public ManagePost manage(BlogPost post, boolean withContent) {
        return manage(List.of(post), withContent).get(0);
    }

    public List<ManagePost> manage(List<BlogPost> posts, boolean withContent) {
        List<String> ids = new ArrayList<>();
        posts.forEach(p -> {
            ids.add(p.getLatestRevisionId());
            ids.add(p.getPublishedRevisionId());
        });
        Map<String, Loaded> loaded = load(ids);
        Map<String, Set<String>> mediaIdsByPost = new HashMap<>();
        Set<String> allMediaIds = new LinkedHashSet<>();
        for (BlogPost p : posts) {
            Set<String> postMedia = new LinkedHashSet<>();
            collectRevisionMedia(loaded.get(p.getLatestRevisionId()), withContent, postMedia);
            collectRevisionMedia(loaded.get(p.getPublishedRevisionId()), withContent, postMedia);
            mediaIdsByPost.put(p.getId(), postMedia);
            allMediaIds.addAll(postMedia);
        }
        Map<String, String> signedUrls = media.managementUrls(allMediaIds);
        Map<String, EventOrganizer> orgs = organizersByPost(posts, loaded);

        return posts.stream().map(p -> {
            Loaded latest = loaded.get(p.getLatestRevisionId());
            Loaded published = p.getPublishedRevisionId() == null ? null : loaded.get(p.getPublishedRevisionId());
            boolean pending = latest != null && latest.revision().getStatus() == RevisionStatus.PENDING_REVIEW;
            Map<String, String> postUrls = new LinkedHashMap<>();
            for (String mediaId : mediaIdsByPost.getOrDefault(p.getId(), Set.of())) {
                String url = signedUrls.get(mediaId);
                if (url != null) postUrls.put(mediaId, url);
            }
            return new ManagePost(p.getId(), p.getSlug(), p.getStatus().name(), p.getAuthorType().name(), p.getAuthorId(),
                    p.getOrganizerId(), p.getPublishedRevisionId(), latest == null ? null : revision(latest, withContent),
                    published == null || published == latest ? null : revision(published, withContent), p.getViewCount(),
                    p.isFeatured(), p.getFeaturedOrder(), toUtc(p.getPublishedAt()), toUtc(p.getCreatedAt()),
                    toUtc(p.getUpdatedAt()), pending, postUrls.isEmpty() ? null : postUrls, author(p, orgs), p.getOrganizerProfileId(), null);
        }).toList();
    }

    /** Tạo bản đồ URL ngắn hạn cho các phiên bản được xem trong màn hình kiểm duyệt Admin. */
    public Map<String, String> managementMediaForRevisions(Loaded... targets) {
        Set<String> ids = new LinkedHashSet<>();
        for (Loaded target : targets) {
            collectRevisionMedia(target, true, ids);
        }
        Map<String, String> urls = media.managementUrls(ids);
        return urls.isEmpty() ? null : urls;
    }

    private void collectRevisionMedia(Loaded target, boolean includeContent, Set<String> out) {
        if (target == null) return;
        BlogRevision r = target.revision();
        if (r.getCoverMediaId() != null) out.add(r.getCoverMediaId());
        if (includeContent && r.getContentJson() != null) {
            BlogMediaService.collectMediaIds(validator.parse(r.getContentJson()), out);
        }
    }

    public AuditEntry audit(ModerationLog l, boolean admin) {
        return new AuditEntry(l.getId(), l.getPostId(), l.getRevisionId(), l.getAction().name(), l.getPreviousStatus(),
                l.getNewStatus(), l.getPerformedBy(), l.getReason(), toUtc(l.getCreatedAt()), admin ? l.getRiskLevel() : null,
                admin ? l.getRiskScore() : null, admin ? l.getRulesetVersion() : null, admin ? l.getRiskAttempt() : null,
                admin ? l.getErrorCode() : null, admin ? l.getOverrideReason() : null);
    }

    /** Dựng danh sách thẻ bài viết công khai chỉ từ phiên bản đang xuất bản của mỗi bài. */
    public List<PostSummary> summaries(List<BlogPost> posts) {
        Map<String, Loaded> loaded = load(posts.stream().map(BlogPost::getPublishedRevisionId).toList());
        Context ctx = context(posts, loaded);
        List<PostSummary> out = new ArrayList<>();
        for (BlogPost p : posts) {
            Loaded l = loaded.get(p.getPublishedRevisionId());
            if (l != null) out.add(summary(p, l, ctx));
        }
        return out;
    }

    /** Dựng chi tiết bài viết công khai: trường tóm tắt của phiên bản đang xuất bản cùng nội dung và danh sách sidebar. */
    public PostDetail detail(BlogPost post, List<PostSummary> related, List<PostSummary> popular) {
        Map<String, Loaded> loaded = load(List.of(post.getPublishedRevisionId()));
        Loaded l = loaded.get(post.getPublishedRevisionId());
        Context ctx = context(List.of(post), loaded);
        PostSummary s = summary(post, l, ctx);
        BlogRevision r = l.revision();
        Set<String> mediaIds = new LinkedHashSet<>();
        Object content = validator.parse(r.getContentJson());
        BlogMediaService.collectMediaIds(content, mediaIds);
        Map<String, String> urls = media.publicUrls(mediaIds);
        Object publicContent = validator.forPublic(r.getContentJson(), ctx.visibleEvents::contains, urls::containsKey);
        return new PostDetail(s.id(), s.slug(), s.title(), s.excerpt(), s.thumbnail(), s.coverImage(), s.category(), s.author(),
                s.tags(), s.publishedAt(), s.readingTime(), s.viewCount(), s.isFeatured(), s.relatedEventIds(), publicContent,
                urls.isEmpty() ? null : urls, blankToNull(r.getCoverAlt()), blankToNull(r.getCoverCaption()),
                toUtc(r.getUpdatedAt()), blankToNull(r.getSeoTitle()), blankToNull(r.getSeoDescription()), related, popular);
    }

    public Term term(Category c) {
        return new Term(c.getId(), c.getName(), c.getSlug());
    }

    public Term term(Tag t) {
        return new Term(t.getId(), t.getName(), t.getSlug());
    }

    private record Context(Map<String, Category> categories, Map<String, Tag> tags, Set<String> visibleEvents,
                           Map<String, String> coverUrls, Map<String, EventOrganizer> organizers) {}

    private Context context(List<BlogPost> posts, Map<String, Loaded> loaded) {
        Set<String> categoryIds = new HashSet<>();
        Set<String> tagIds = new HashSet<>();
        Set<String> eventIds = new LinkedHashSet<>();
        Set<String> coverIds = new HashSet<>();
        loaded.values().forEach(l -> {
            if (l.revision().getCategoryId() != null) categoryIds.add(l.revision().getCategoryId());
            if (l.revision().getCoverMediaId() != null) coverIds.add(l.revision().getCoverMediaId());
            tagIds.addAll(l.tagIds());
            eventIds.addAll(l.eventIds());
        });
        return new Context(
                categories.findAllById(categoryIds).stream().collect(Collectors.toMap(Category::getId, c -> c)),
                tags.findAllById(tagIds).stream().collect(Collectors.toMap(Tag::getId, t -> t)),
                visibility.publicIds(eventIds), media.publicUrls(coverIds), organizersByPost(posts, loaded));
    }

    Map<String, EventOrganizer> organizersByPost(List<BlogPost> posts, Map<String, Loaded> loaded) {
        List<BlogPost> organizerPosts = posts.stream()
                .filter(p -> p.getAuthorType() == AuthorType.ORGANIZER)
                .toList();
        if (organizerPosts.isEmpty()) return Map.of();

        Set<String> profileIds = new LinkedHashSet<>();
        Set<String> eventIds = new LinkedHashSet<>();
        for (BlogPost p : organizerPosts) {
            if (p.getOrganizerProfileId() != null && !p.getOrganizerProfileId().isBlank()) {
                profileIds.add(p.getOrganizerProfileId());
            }
            Loaded latest = p.getLatestRevisionId() == null ? null : loaded.get(p.getLatestRevisionId());
            if (latest != null) eventIds.addAll(latest.eventIds());
            Loaded published = p.getPublishedRevisionId() == null ? null : loaded.get(p.getPublishedRevisionId());
            if (published != null) eventIds.addAll(published.eventIds());
        }

        Map<String, EventOrganizer> profilesById = profileIds.isEmpty() ? Map.of()
                : organizers.findAllById(profileIds).stream().collect(Collectors.toMap(EventOrganizer::getId, o -> o));
        Map<String, Event> eventsById = eventIds.isEmpty() ? Map.of()
                : eventRepository.findByIdInWithOrganizers(eventIds).stream().collect(Collectors.toMap(Event::getId, e -> e));
        Map<String, EventOrganizer> fallbackByUserId = new HashMap<>();

        Map<String, EventOrganizer> resolved = new HashMap<>();
        for (BlogPost p : organizerPosts) {
            EventOrganizer candidate = null;
            if (p.getOrganizerProfileId() != null) {
                EventOrganizer explicit = profilesById.get(p.getOrganizerProfileId());
                if (explicit != null) {
                    if (hasName(explicit)) {
                        resolved.put(p.getId(), explicit);
                        continue;
                    }
                    candidate = explicit;
                }
            }
            EventOrganizer fromEvents = resolveFromLinkedEvents(p, loaded, eventsById);
            if (fromEvents != null) {
                if (hasName(fromEvents)) {
                    resolved.put(p.getId(), fromEvents);
                    continue;
                }
                if (candidate == null) candidate = fromEvents;
            }
            if (p.getOrganizerId() != null) {
                EventOrganizer userOrg = fallbackByUserId.computeIfAbsent(p.getOrganizerId(), uid -> {
                    List<EventOrganizer> list = organizers.findByUserIdOrderByCreatedAtDesc(uid);
                    return list.stream().filter(BlogAssembler::hasName).findFirst().orElse(list.isEmpty() ? null : list.get(0));
                });
                if (userOrg != null && (hasName(userOrg) || candidate == null)) {
                    resolved.put(p.getId(), userOrg);
                    continue;
                }
            }
            if (candidate != null) resolved.put(p.getId(), candidate);
        }
        return resolved;
    }

    private static EventOrganizer resolveFromLinkedEvents(BlogPost p, Map<String, Loaded> loaded, Map<String, Event> eventsById) {
        List<String> orderedEventIds = new ArrayList<>();
        Loaded latest = p.getLatestRevisionId() == null ? null : loaded.get(p.getLatestRevisionId());
        if (latest != null) orderedEventIds.addAll(latest.eventIds());
        Loaded published = p.getPublishedRevisionId() == null ? null : loaded.get(p.getPublishedRevisionId());
        if (published != null) orderedEventIds.addAll(published.eventIds());
        EventOrganizer first = null;
        for (String eventId : orderedEventIds) {
            Event ev = eventsById.get(eventId);
            if (ev == null || ev.getOrganizers() == null) continue;
            for (EventOrganizer eo : ev.getOrganizers()) {
                if (hasName(eo)) return eo;
                if (first == null) first = eo;
            }
        }
        return first;
    }

    private static boolean hasName(EventOrganizer org) {
        return org != null && org.getName() != null && !org.getName().isBlank();
    }

    private PostSummary summary(BlogPost p, Loaded l, Context ctx) {
        BlogRevision r = l.revision();
        Category category = ctx.categories().get(r.getCategoryId());
        String cover = r.getCoverMediaId() == null ? null : ctx.coverUrls().get(r.getCoverMediaId());
        List<Term> tagTerms = l.tagIds().stream().map(ctx.tags()::get).filter(Objects::nonNull).map(this::term).toList();
        List<String> events = l.eventIds().stream().filter(ctx.visibleEvents()::contains).toList();
        return new PostSummary(p.getId(), p.getSlug(), r.getTitle(), r.getExcerpt(), cover, cover,
                category == null ? BlogPostSpecs.OTHER : term(category), author(p, ctx.organizers()),
                tagTerms.isEmpty() ? List.of(BlogPostSpecs.OTHER) : tagTerms, toUtc(p.getPublishedAt()), r.getReadingTime(),
                p.getViewCount(), p.isFeatured(), events);
    }

    Author author(BlogPost p, Map<String, EventOrganizer> orgsByPostId) {
        if (p.getAuthorType() == AuthorType.ADMIN) return new Author(OFFICIAL_NAME, null, AuthorType.ADMIN.name(), null);
        EventOrganizer o = orgsByPostId.get(p.getId());
        String name = o == null || o.getName() == null || o.getName().isBlank() ? ORGANIZER_FALLBACK : o.getName();
        String profileId = o != null && Objects.equals(o.getId(), p.getOrganizerProfileId())
                && o.getStatus() != EventOrganizerStatus.REVOKED ? o.getId() : null;
        return new Author(name, o == null ? null : blankToNull(o.getAvatarUrl()), AuthorType.ORGANIZER.name(), profileId);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
