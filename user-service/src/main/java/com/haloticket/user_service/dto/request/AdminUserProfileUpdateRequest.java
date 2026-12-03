package com.haloticket.user_service.dto.request;

import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;

import java.util.Set;

/** Cập nhật các trường được gửi. Chuỗi rỗng ở phoneNumber xóa số điện thoại. */
public record AdminUserProfileUpdateRequest(String fullName, String phoneNumber, Set<Role> roles,
                                            UserStatus status, String reason) {
}
