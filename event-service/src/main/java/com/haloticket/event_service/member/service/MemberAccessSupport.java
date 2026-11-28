package com.haloticket.event_service.member.service;

import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.authz.EventAccess;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.EventPermissions;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Tiện ích xác thực người gọi và kiểm tra vai trò, quyền hạn trong phạm vi thành viên sự kiện. */
@Component
@RequiredArgsConstructor
class MemberAccessSupport {

    private final EventPermissions permissions;
    private final CallerIds callers;

    /** Id người gọi trong user-service; token sai trả 401, user-service ngừng hoạt động trả 503. */
    String userIdFromAuth(String authorization) {
        return callers.userId(authorization);
    }

    /** Tính vai trò và quyền của một người dùng trên sự kiện (admin nền tảng được tính riêng). */
    EventAccess accessOf(String eventId, String userId) {
        return permissions.forUser(userId, eventId, EventAccessService.isPlatformAdmin());
    }

    /**
     * Bắt buộc người dùng có một trong các vai trò cho phép.
     * @param eventId id sự kiện
     * @param userId id người dùng
     * @param allowedRoles các vai trò được chấp nhận
     * @return vai trò thực tế của người dùng
     * @throws ResponseStatusException 403 {@code ACCOUNT_INACTIVE} khi tài khoản thành viên bị khóa, 403 {@code FORBIDDEN_ROLE} khi vai trò không nằm trong danh sách
     */
    StaffRole requireRole(String eventId, String userId, StaffRole... allowedRoles) {
        EventAccess access = accessOf(eventId, userId);
        if (access.inactive()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ACCOUNT_INACTIVE");
        }
        for (StaffRole role : allowedRoles) {
            if (access.role() == role) {
                return role;
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE");
    }

    /** Id phân công trên đường dẫn phải thuộc sự kiện trên đường dẫn (nếu không trả 404 như thể nó không tồn tại). */
    void requireAssignmentOfEvent(StaffAssignment assignment, String eventId) {
        if (assignment.getEvent() == null || !eventId.equals(assignment.getEvent().getId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND");
        }
    }
}

