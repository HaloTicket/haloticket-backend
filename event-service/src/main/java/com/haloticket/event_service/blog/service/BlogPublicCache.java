package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.blog.dto.BlogDtos.PostDetail;
import com.haloticket.event_service.blog.dto.BlogDtos.PostList;
import com.haloticket.event_service.blog.dto.BlogDtos.PostSummary;
import com.haloticket.event_service.blog.dto.BlogDtos.Term;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Cache-Aside trên Redis cho dữ liệu Blog công khai (danh mục, tag, bài nổi bật, danh sách, chi tiết).
 * <ul>
 *   <li>Mọi khóa đều có TTL hữu hạn; danh sách và chi tiết dùng khóa thế hệ ({@code blog:gen:*}) để hủy hàng loạt O(1).</li>
 *   <li>Hủy cache chỉ diễn ra sau khi giao dịch DB commit thành công ({@code AFTER_COMMIT}) qua {@link BlogDomainEvent}.</li>
 *   <li>Khi Redis lỗi hoặc chưa bật, mọi thao tác tự động rơi về PostgreSQL an toàn, không làm gián đoạn request.</li>
 * </ul>
 */
@Component
@Slf4j
public class BlogPublicCache {

    private static final String KEY_CATEGORIES = "blog:categories";
    private static final String KEY_TAGS = "blog:tags";
    private static final String KEY_FEATURED = "blog:featured";
    private static final String KEY_LIST_GEN = "blog:gen:list";
    private static final String KEY_DETAIL_GEN = "blog:gen:detail";

    private static final TypeReference<List<Term>> TERM_LIST = new TypeReference<>() {};
    private static final TypeReference<List<PostSummary>> SUMMARY_LIST = new TypeReference<>() {};

    /** Bản ghi chi tiết lưu trong cache kèm {@code publishedRevisionId} để đối chiếu cổng hiển thị DB. */
    public record CachedDetail(String publishedRevisionId, PostDetail detail) {}

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ObjectMapper mapper;

    @Value("${blog.cache.enabled:true}")
    private boolean enabled = true;

    @Value("${blog.cache.categories-ttl-seconds:1800}")
    private long categoriesTtlSeconds = 1800L;

    @Value("${blog.cache.tags-ttl-seconds:1800}")
    private long tagsTtlSeconds = 1800L;

    @Value("${blog.cache.featured-ttl-seconds:300}")
    private long featuredTtlSeconds = 300L;

    @Value("${blog.cache.list-ttl-seconds:180}")
    private long listTtlSeconds = 180L;

    @Value("${blog.cache.detail-ttl-seconds:900}")
    private long detailTtlSeconds = 900L;

    public BlogPublicCache(ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redisProvider = redisProvider;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public List<Term> getOrLoadCategories(Supplier<List<Term>> loader) {
        return getOrLoad(KEY_CATEGORIES, TERM_LIST, categoriesTtlSeconds, loader);
    }

    public List<Term> getOrLoadTags(Supplier<List<Term>> loader) {
        return getOrLoad(KEY_TAGS, TERM_LIST, tagsTtlSeconds, loader);
    }

    public List<PostSummary> getOrLoadFeatured(Supplier<List<PostSummary>> loader) {
        return getOrLoad(KEY_FEATURED, SUMMARY_LIST, featuredTtlSeconds, loader);
    }

    public PostList getOrLoadList(String q, String category, String tag, String sort, int page, int size,
                                  Supplier<PostList> loader) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null) return loader.get();
        String key = listKey(redis, q, category, tag, sort, page, size);
        if (key == null) return loader.get();
        return getOrLoadDirect(redis, key, PostList.class, listTtlSeconds, loader);
    }

    public Optional<CachedDetail> getDetail(String slug) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null) return Optional.empty();
        try {
            String key = detailKey(redis, slug);
            String raw = redis.opsForValue().get(key);
            if (raw == null || raw.isBlank()) return Optional.empty();
            return Optional.ofNullable(mapper.readValue(raw, CachedDetail.class));
        } catch (Exception e) {
            log.warn("Lỗi đọc cache chi tiết Blog cho slug {}: {}", slug, e.getMessage());
            return Optional.empty();
        }
    }

    public void putDetail(String slug, String publishedRevisionId, PostDetail detail) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null || detail == null) return;
        try {
            String key = detailKey(redis, slug);
            redis.opsForValue().set(key, mapper.writeValueAsString(new CachedDetail(publishedRevisionId, detail)),
                    Duration.ofSeconds(clampTtl(detailTtlSeconds)));
        } catch (Exception e) {
            log.warn("Lỗi ghi cache chi tiết Blog cho slug {}: {}", slug, e.getMessage());
        }
    }

    public void evictDetail(String slug) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null || slug == null || slug.isBlank()) return;
        try {
            redis.delete(detailKey(redis, slug));
        } catch (Exception e) {
            log.warn("Lỗi xóa cache chi tiết Blog cho slug {}: {}", slug, e.getMessage());
        }
    }

    /**
     * Hủy cache công khai sau khi giao dịch DB commit thành công.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDomainEvent(BlogDomainEvent event) {
        if (event == null || event.type() == null) return;
        switch (event.type()) {
            case PUBLISHED, APPROVED, UNPUBLISHED, RESTORED, FEATURED_CHANGED -> invalidatePublicContent(event.slug());
            case TAXONOMY_CHANGED -> invalidateTaxonomyAndPublic();
            default -> {
                // SUBMITTED / WITHDRAWN không làm thay đổi nội dung đang công khai
            }
        }
    }

    public void invalidatePublicContent(String slug) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null) return;
        try {
            if (slug != null && !slug.isBlank()) {
                redis.delete(detailKey(redis, slug));
            }
            redis.delete(KEY_FEATURED);
            redis.opsForValue().increment(KEY_LIST_GEN);
            redis.opsForValue().increment(KEY_DETAIL_GEN);
        } catch (Exception e) {
            log.warn("Lỗi hủy cache nội dung Blog công khai: {}", e.getMessage());
        }
    }

    public void invalidateTaxonomyAndPublic() {
        StringRedisTemplate redis = activeRedis();
        if (redis == null) return;
        try {
            redis.delete(List.of(KEY_CATEGORIES, KEY_TAGS, KEY_FEATURED));
            redis.opsForValue().increment(KEY_LIST_GEN);
            redis.opsForValue().increment(KEY_DETAIL_GEN);
        } catch (Exception e) {
            log.warn("Lỗi hủy cache danh mục/tag Blog: {}", e.getMessage());
        }
    }

    private <T> T getOrLoad(String key, TypeReference<T> type, long ttlSeconds, Supplier<T> loader) {
        StringRedisTemplate redis = activeRedis();
        if (redis == null) return loader.get();
        try {
            String raw = redis.opsForValue().get(key);
            if (raw != null && !raw.isBlank()) {
                return mapper.readValue(raw, type);
            }
        } catch (Exception e) {
            log.warn("Lỗi đọc cache Blog ({}): {}", key, e.getMessage());
            return loader.get();
        }
        T loaded = loader.get();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(loaded), Duration.ofSeconds(clampTtl(ttlSeconds)));
        } catch (Exception e) {
            log.warn("Lỗi ghi cache Blog ({}): {}", key, e.getMessage());
        }
        return loaded;
    }

    private <T> T getOrLoadDirect(StringRedisTemplate redis, String key, Class<T> type, long ttlSeconds, Supplier<T> loader) {
        try {
            String raw = redis.opsForValue().get(key);
            if (raw != null && !raw.isBlank()) {
                return mapper.readValue(raw, type);
            }
        } catch (Exception e) {
            log.warn("Lỗi đọc cache Blog ({}): {}", key, e.getMessage());
            return loader.get();
        }
        T loaded = loader.get();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(loaded), Duration.ofSeconds(clampTtl(ttlSeconds)));
        } catch (Exception e) {
            log.warn("Lỗi ghi cache Blog ({}): {}", key, e.getMessage());
        }
        return loaded;
    }

    private String listKey(StringRedisTemplate redis, String q, String category, String tag, String sort, int page, int size) {
        try {
            String gen = generation(redis, KEY_LIST_GEN);
            String signature = String.join("|",
                    nullSafe(q), nullSafe(category), nullSafe(tag), nullSafe(sort),
                    String.valueOf(page), String.valueOf(size));
            return "blog:list:v" + gen + ":" + sha256Hex(signature).substring(0, 24);
        } catch (Exception e) {
            log.warn("Lỗi tạo khóa cache danh sách Blog: {}", e.getMessage());
            return null;
        }
    }

    private String detailKey(StringRedisTemplate redis, String slug) {
        String gen = generation(redis, KEY_DETAIL_GEN);
        return "blog:post:v" + gen + ":" + slug.trim().toLowerCase();
    }

    private static String generation(StringRedisTemplate redis, String genKey) {
        String val = redis.opsForValue().get(genKey);
        return val == null || val.isBlank() ? "0" : val;
    }

    private StringRedisTemplate activeRedis() {
        return enabled ? redisProvider.getIfAvailable() : null;
    }

    private static long clampTtl(long ttl) {
        return Math.max(30L, Math.min(ttl, 3600L));
    }

    private static String nullSafe(String v) {
        return v == null ? "" : v.trim();
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
