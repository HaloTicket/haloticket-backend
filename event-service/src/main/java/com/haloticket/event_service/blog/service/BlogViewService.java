package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.blog.dto.BlogDtos.ViewRecordResponse;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository.PublishedGate;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Ghi nhận lượt đọc bài viết Blog công khai với chống trùng lặp (dedup) theo cửa sổ thời gian:
 * <ul>
 *   <li>Chỉ đếm bài viết đang {@code PUBLISHED}; loại trừ hoàn toàn chế độ xem trước ({@code preview=true}).</li>
 *   <li>Người dùng đã đăng nhập được định danh bằng ID chuẩn ({@link CallerIds}); khách ẩn danh dùng cookie
 *       {@code ht_blog_vid} do server tự cấp (HttpOnly, SameSite=Lax).</li>
 *   <li>Chống trùng ưu tiên Redis ({@code SET NX EX}), có bộ nhớ dự phòng giới hạn kích thước khi Redis gặp sự cố.</li>
 *   <li>Lượt xem hợp lệ được cộng trực tiếp trong giao dịch PostgreSQL để bảo đảm bền vững, không mất dữ liệu.</li>
 * </ul>
 */
@Service
@Slf4j
public class BlogViewService {

    public static final String ANONYMOUS_COOKIE_NAME = "ht_blog_vid";
    private static final Pattern UUID_PATTERN = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final int MAX_FALLBACK_ENTRIES = 10_000;

    private final BlogPostRepository posts;
    private final CallerIds callerIds;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ConcurrentHashMap<String, Instant> fallbackDedup = new ConcurrentHashMap<>();

    @Value("${blog.views.dedup-ttl-seconds:1800}")
    private long dedupTtlSeconds = 1800L;

    @Value("${blog.cache.enabled:true}")
    private boolean redisEnabled = true;

    public BlogViewService(BlogPostRepository posts, CallerIds callerIds, ObjectProvider<StringRedisTemplate> redisProvider) {
        this.posts = posts;
        this.callerIds = callerIds;
        this.redisProvider = redisProvider;
    }

    @Transactional
    public ViewRecordResponse recordView(String slug, boolean preview, String authorization,
                                         HttpServletRequest request, HttpServletResponse response) {
        String normalizedSlug = slug == null ? "" : slug.trim().toLowerCase(Locale.ROOT);
        PublishedGate gate = posts.findPublishedGateBySlug(normalizedSlug)
                .orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_POST_NOT_FOUND"));
        if (preview) {
            return new ViewRecordResponse(normalizedSlug, gate.getViewCount(), false);
        }

        String viewerKey = resolveViewerKey(authorization, request, response);
        boolean firstView = claimDedupWindow(gate.getId(), viewerKey);
        if (!firstView) {
            return new ViewRecordResponse(normalizedSlug, gate.getViewCount(), false);
        }

        int updated = posts.incrementViewCount(gate.getId());
        long latestCount = updated > 0
                ? posts.findViewCountById(gate.getId()).orElse(gate.getViewCount() + 1)
                : gate.getViewCount();
        return new ViewRecordResponse(normalizedSlug, latestCount, updated > 0);
    }

    private String resolveViewerKey(String authorization, HttpServletRequest request, HttpServletResponse response) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof Jwt jwt) {
            if (authorization != null && !authorization.isBlank()) {
                try {
                    String canonical = callerIds.userId(authorization);
                    if (canonical != null && !canonical.isBlank()) {
                        return "u:" + canonical;
                    }
                } catch (Exception ignored) {
                    // rơi về JWT subject nếu user-service tạm thời không sẵn sàng
                }
            }
            if (jwt.getSubject() != null && !jwt.getSubject().isBlank()) {
                return "u:" + jwt.getSubject();
            }
        }

        String existingCookie = readAnonymousCookie(request);
        if (existingCookie != null) {
            return "a:" + existingCookie;
        }
        String issued = UUID.randomUUID().toString();
        ResponseCookie cookie = ResponseCookie.from(ANONYMOUS_COOKIE_NAME, issued)
                .httpOnly(true)
                .secure(request != null && request.isSecure())
                .sameSite("Lax")
                .path("/api/blog")
                .maxAge(Duration.ofDays(30))
                .build();
        if (response != null) {
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return "a:" + issued;
    }

    private static String readAnonymousCookie(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) return null;
        for (Cookie cookie : request.getCookies()) {
            if (ANONYMOUS_COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null
                    && UUID_PATTERN.matcher(cookie.getValue().trim()).matches()) {
                return cookie.getValue().trim();
            }
        }
        return null;
    }

    private boolean claimDedupWindow(String postId, String viewerKey) {
        long ttl = Math.max(60L, dedupTtlSeconds);
        String dedupKey = "blog:view:dedup:" + postId + ":" + viewerKey;
        StringRedisTemplate redis = redisEnabled ? redisProvider.getIfAvailable() : null;
        if (redis != null) {
            try {
                Boolean acquired = redis.opsForValue().setIfAbsent(dedupKey, "1", Duration.ofSeconds(ttl));
                return Boolean.TRUE.equals(acquired);
            } catch (Exception e) {
                log.warn("Redis dedup lượt xem tạm lỗi, chuyển sang bộ nhớ dự phòng: {}", e.getMessage());
            }
        }
        return claimFallbackMemory(dedupKey, ttl);
    }

    private boolean claimFallbackMemory(String key, long ttlSeconds) {
        Instant now = Instant.now();
        if (fallbackDedup.size() > MAX_FALLBACK_ENTRIES) {
            fallbackDedup.entrySet().removeIf(entry -> entry.getValue().isBefore(now));
            if (fallbackDedup.size() > MAX_FALLBACK_ENTRIES) {
                fallbackDedup.clear();
            }
        }
        Instant expiresAt = now.plusSeconds(ttlSeconds);
        boolean[] claimed = {false};
        fallbackDedup.compute(key, (k, existing) -> {
            if (existing == null || existing.isBefore(now)) {
                claimed[0] = true;
                return expiresAt;
            }
            return existing;
        });
        return claimed[0];
    }

    /** Xóa bộ nhớ dự phòng (chỉ dùng trong kiểm thử). */
    void clearFallbackDedup() {
        fallbackDedup.clear();
    }
}
