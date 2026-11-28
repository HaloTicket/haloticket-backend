package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.authz.EventAccessService;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Xác định danh tính chuẩn của người gọi từ Bearer token. Mã BTC luôn lấy từ user-service (không tin request body
 * hay subject trực tiếp), và điều kiện hoạt động của BTC được kiểm tra trực tiếp mỗi lần gọi.
 */
@Component
@RequiredArgsConstructor
public class BlogCallerResolver {
    private final UserServiceClient users;
    private final CallerIds callers;
    private final EventAccessService access;

    /**
     * Xác thực người gọi API BTC: trả 401 nếu thiếu/sai token, 503 nếu user-service lỗi.
     * Người dùng không đủ điều kiện BTC vẫn được trả về với {@code eligibleOrganizer=false} để kiểm tra quyền thành viên sự kiện.
     */
    public BlogActor organizer(String authorization) {
        if (authorization == null || authorization.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        OrganizerEligibilityResponse response;
        try {
            response = users.getOrganizerEligibility(authorization);
        } catch (FeignException.Unauthorized | FeignException.Forbidden rejected) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        } catch (Exception failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "USER_SERVICE_UNAVAILABLE", failure);
        }
        if (response == null || response.userId() == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        return new BlogActor(response.userId(), EventAccessService.isPlatformAdmin(), response.eligible());
    }

    /** Xác thực người gọi API Admin: bắt buộc có ROLE_ADMIN (401/403 nếu không). */
    public BlogActor admin(String authorization) {
        access.requirePlatformAdmin();
        return new BlogActor(callers.userId(authorization), true, false);
    }
}
