package com.haloticket.event_service.shared.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/** Client Feign nội bộ lấy danh sách userId của các quản trị viên nền tảng đang hoạt động. */
@FeignClient(
        name = "user-service",
        contextId = "notificationAdminDirectoryClient",
        path = "/api/internal/notification-recipients",
        configuration = InternalTokenFeignConfig.class
)
public interface NotificationAdminDirectoryClient {

    record Account(String userId) {}

    @GetMapping("/resolve")
    Account resolve(@RequestParam("identifier") String identifier);

    @GetMapping("/admins")
    List<String> activeAdminIds(@RequestParam("limit") int limit);
}
