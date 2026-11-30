package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.haloticket.event_service.interaction.dto.InteractionDtos.PageResult;
import com.haloticket.event_service.interaction.dto.InteractionDtos.PublicReviewItem;
import com.haloticket.event_service.interaction.dto.InteractionDtos.RatingSummaryDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.function.Supplier;

/**
 * Cache-Aside trên Redis cho dữ liệu thống kê sao và danh sách đánh giá công khai (ẩn danh).
 * <ul>
 *   <li>{@code rating:event:{eventId}} và {@code rating:organizer:{organizerId}}: TTL 5 phút.</li>
 *   <li>{@code reviews:event:{eventId}:g{gen}:{hash}} và {@code reviews:organizer:{orgId}:g{gen}:{hash}}: TTL 2 phút, chỉ cache cho request ẩn danh.</li>
 *   <li>Mọi lỗi Redis đều rơi về MongoDB an toàn.</li>
 * </ul>
 */
@Component
@Slf4j
public class InteractionPublicCache {

    private static final Duration SUMMARY_TTL = Duration.ofMinutes(5);
    private static final Duration REVIEW_LIST_TTL = Duration.ofMinutes(2);

    private static final TypeReference<RatingSummaryDto> SUMMARY_TYPE = new TypeReference<>() {};
    private static final TypeReference<PageResult<PublicReviewItem>> REVIEW_PAGE_TYPE = new TypeReference<>() {};

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Value("${interaction.cache.enabled:true}")
    private boolean enabled = true;

    public InteractionPublicCache(ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redisProvider = redisProvider;
    }

    public RatingSummaryDto getOrLoadEventSummary(String eventId, Supplier<RatingSummaryDto> loader) {
        return getOrLoad("rating:event:" + safe(eventId), SUMMARY_TYPE, SUMMARY_TTL, loader);
    }

    public RatingSummaryDto getOrLoadOrganizerSummary(String organizerId, Supplier<RatingSummaryDto> loader) {
        return getOrLoad("rating:organizer:" + safe(organizerId), SUMMARY_TYPE, SUMMARY_TTL, loader);
    }

    public PageResult<PublicReviewItem> getOrLoadEventReviews(
            String eventId, String filterSignature, Supplier<PageResult<PublicReviewItem>> loader) {
        String gen = currentGeneration("reviews:gen:event:" + safe(eventId));
        String key = "reviews:event:" + safe(eventId) + ":g" + gen + ":" + hash(filterSignature);
        return getOrLoad(key, REVIEW_PAGE_TYPE, REVIEW_LIST_TTL, loader);
    }

    public PageResult<PublicReviewItem> getOrLoadOrganizerReviews(
            String organizerId, String filterSignature, Supplier<PageResult<PublicReviewItem>> loader) {
        String gen = currentGeneration("reviews:gen:organizer:" + safe(organizerId));
        String key = "reviews:organizer:" + safe(organizerId) + ":g" + gen + ":" + hash(filterSignature);
        return getOrLoad(key, REVIEW_PAGE_TYPE, REVIEW_LIST_TTL, loader);
    }

    public void evictEvent(String eventId) {
        if (eventId == null || eventId.isBlank()) return;
        String safeId = safe(eventId);
        evictKey("rating:event:" + safeId);
        bumpGeneration("reviews:gen:event:" + safeId);
    }

    public void evictOrganizer(String organizerId) {
        if (organizerId == null || organizerId.isBlank()) return;
        String safeId = safe(organizerId);
        evictKey("rating:organizer:" + safeId);
        bumpGeneration("reviews:gen:organizer:" + safeId);
    }

    public void evictEventAndOrganizer(String eventId, String organizerId) {
        evictEvent(eventId);
        evictOrganizer(organizerId);
    }

    private <T> T getOrLoad(String key, TypeReference<T> type, Duration ttl, Supplier<T> loader) {
        StringRedisTemplate redis = enabled ? redisProvider.getIfAvailable() : null;
        if (redis == null) {
            return loader.get();
        }
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null && !cached.isBlank()) {
                return mapper.readValue(cached, type);
            }
        } catch (Exception ex) {
            log.debug("Interaction cache read miss/error for {}: {}", key, ex.getMessage());
        }

        T fresh = loader.get();
        if (fresh != null) {
            try {
                redis.opsForValue().set(key, mapper.writeValueAsString(fresh), ttl);
            } catch (Exception ex) {
                log.debug("Interaction cache write skipped for {}: {}", key, ex.getMessage());
            }
        }
        return fresh;
    }

    private void evictKey(String key) {
        StringRedisTemplate redis = enabled ? redisProvider.getIfAvailable() : null;
        if (redis == null) return;
        try {
            redis.delete(key);
        } catch (Exception ex) {
            log.debug("Interaction cache delete failed for {}: {}", key, ex.getMessage());
        }
    }

    private String currentGeneration(String genKey) {
        StringRedisTemplate redis = enabled ? redisProvider.getIfAvailable() : null;
        if (redis == null) return "0";
        try {
            String val = redis.opsForValue().get(genKey);
            return val != null && !val.isBlank() ? val : "0";
        } catch (Exception ex) {
            return "0";
        }
    }

    private void bumpGeneration(String genKey) {
        StringRedisTemplate redis = enabled ? redisProvider.getIfAvailable() : null;
        if (redis == null) return;
        try {
            redis.opsForValue().increment(genKey);
        } catch (Exception ex) {
            log.debug("Interaction generation bump failed for {}: {}", genKey, ex.getMessage());
        }
    }

    private static String safe(String value) {
        return value == null ? "null" : value.trim();
    }

    private static String hash(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((raw == null ? "" : raw).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(raw == null ? 0 : raw.hashCode());
        }
    }
}
