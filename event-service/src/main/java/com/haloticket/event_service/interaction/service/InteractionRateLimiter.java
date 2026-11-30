package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.interaction.exception.InteractionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Giới hạn tần suất ghi dữ liệu Interaction theo người dùng trên Redis (fixed-window counter).
 * Khi Redis không sẵn sàng hoặc bị tắt, yêu cầu vẫn đi qua an toàn thay vì chặn toàn bộ hệ thống.
 */
@Component
@Slf4j
public class InteractionRateLimiter {

    private static final int REVIEW_CREATE_LIMIT = 5;
    private static final long REVIEW_CREATE_WINDOW_SEC = 600L;

    private static final int COMMENT_CREATE_LIMIT = 10;
    private static final long COMMENT_CREATE_WINDOW_SEC = 60L;

    private static final int REPORT_CREATE_LIMIT = 10;
    private static final long REPORT_CREATE_WINDOW_SEC = 600L;

    private static final int MEDIA_UPLOAD_LIMIT = 20;
    private static final long MEDIA_UPLOAD_WINDOW_SEC = 600L;

    private final ObjectProvider<StringRedisTemplate> redisProvider;

    @Value("${interaction.rate-limit.enabled:true}")
    private boolean enabled = true;

    public InteractionRateLimiter(ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redisProvider = redisProvider;
    }

    public void checkReviewCreate(String userId) {
        enforce("review_create", userId, REVIEW_CREATE_LIMIT, REVIEW_CREATE_WINDOW_SEC);
    }

    public void checkCommentCreate(String userId) {
        enforce("comment_create", userId, COMMENT_CREATE_LIMIT, COMMENT_CREATE_WINDOW_SEC);
    }

    public void checkReportCreate(String userId) {
        enforce("report_create", userId, REPORT_CREATE_LIMIT, REPORT_CREATE_WINDOW_SEC);
    }

    public void checkMediaUpload(String userId) {
        enforce("media_upload", userId, MEDIA_UPLOAD_LIMIT, MEDIA_UPLOAD_WINDOW_SEC);
    }

    void enforce(String action, String userId, int maxRequests, long windowSeconds) {
        if (!enabled || userId == null || userId.isBlank()) {
            return;
        }
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        String key = "interaction:rl:" + action + ":" + userId.trim();
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofSeconds(windowSeconds));
            }
            if (count != null && count > maxRequests) {
                throw new InteractionException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED",
                        "Bạn thao tác quá nhanh, vui lòng thử lại sau ít phút");
            }
        } catch (InteractionException limited) {
            throw limited;
        } catch (Exception ex) {
            log.warn("Bỏ qua rate-limit Redis cho {} vì Redis tạm lỗi: {}", key, ex.getMessage());
        }
    }
}
