package com.haloticket.notification_service.dto.response;

import com.haloticket.notification_service.enums.InboxCategory;

import java.util.List;
import java.util.Map;

/** Paginated notification inbox response with unread badge count and per-category totals. */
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
