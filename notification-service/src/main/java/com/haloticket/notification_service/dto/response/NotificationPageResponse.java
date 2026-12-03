package com.haloticket.notification_service.dto.response;

import com.haloticket.notification_service.enums.InboxCategory;

import java.util.List;
import java.util.Map;

/** Phản hồi phân trang hộp thư thông báo kèm số chưa đọc và tổng theo từng danh mục. */
public record NotificationPageResponse(
        List<NotificationResponse> items,
        int page,
        int size,
        long total,
        int totalPages,
        long unreadCount,
        Map<InboxCategory, Long> countsByCategory
) {
}
