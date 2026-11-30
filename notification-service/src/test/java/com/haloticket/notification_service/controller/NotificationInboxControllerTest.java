package com.haloticket.notification_service.controller;

import com.haloticket.notification_service.authz.NotificationScopeGuard;
import com.haloticket.notification_service.dto.response.NotificationPageResponse;
import com.haloticket.notification_service.dto.response.NotificationResponse;
import com.haloticket.notification_service.dto.response.UnreadCountResponse;
import com.haloticket.notification_service.enums.InboxCategory;
import com.haloticket.notification_service.enums.InboxChannel;
import com.haloticket.notification_service.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NotificationInboxControllerTest {

    @Test
    void inboxDefaultsToPublicAndReadAllUsesSelectedChannel() throws Exception {
        var service = mock(NotificationService.class);
        var scopes = mock(NotificationScopeGuard.class);
        var aliases = Set.of("owner", "jwt-subject");
        when(scopes.inboxAliases("owner", InboxChannel.PUBLIC)).thenReturn(aliases);
        when(scopes.inboxAliases("owner", InboxChannel.STAFF)).thenReturn(aliases);
        when(scopes.inboxAliases("owner", InboxChannel.ALL)).thenReturn(aliases);
        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(service, scopes)).build();
        var inbox = "/api/notifications/users/owner";

        mvc.perform(get(inbox)).andExpect(status().isOk());
        mvc.perform(get(inbox).param("channel", "STAFF")).andExpect(status().isOk());
        mvc.perform(patch(inbox + "/read-all").param("channel", "ALL")).andExpect(status().isOk());
        verify(service).getUserNotifications(aliases, InboxChannel.PUBLIC);
        verify(service).getUserNotifications(aliases, InboxChannel.STAFF);
        verify(service).markAllAsRead(eq(aliases), any(), eq(InboxChannel.ALL));
    }

    @Test
    void pageAndUnreadCountEndpointsForwardFiltersAndRespectScopeAliases() throws Exception {
        var service = mock(NotificationService.class);
        var scopes = mock(NotificationScopeGuard.class);
        var aliases = Set.of("owner", "jwt-subject");
        when(scopes.inboxAliases("owner", InboxChannel.PUBLIC, false)).thenReturn(aliases);

        var item = NotificationResponse.builder()
                .id("n-1")
                .userId("owner")
                .type("REVIEW_CREATED")
                .inboxCategory(InboxCategory.INTERACTION)
                .organizerId("org-1")
                .organizerName("Halo Live")
                .aggregatedCount(3)
                .groupKey("REVIEW_CREATED:ev-1")
                .title("Có 3 đánh giá mới")
                .build();
        var pageResponse = new NotificationPageResponse(
                List.of(item), 1, 10, 15L, 2, 4L, Map.of(InboxCategory.INTERACTION, 15L));
        when(service.getUserNotificationsPage(aliases, InboxChannel.PUBLIC, "UNREAD", InboxCategory.INTERACTION,
                "org-1", "đánh giá", 1, 10)).thenReturn(pageResponse);
        when(service.getUserNotificationsPage(aliases, InboxChannel.PUBLIC, "ALL", null,
                null, null, 0, 20))
                .thenReturn(new NotificationPageResponse(List.of(), 0, 20, 0L, 0, 0L, Map.of()));
        when(service.getUnreadCount(aliases, InboxChannel.PUBLIC)).thenReturn(new UnreadCountResponse(4L));

        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(service, scopes)).build();

        mvc.perform(get("/api/notifications/users/owner/page")
                        .param("channel", "PUBLIC")
                        .param("status", "UNREAD")
                        .param("category", "INTERACTION")
                        .param("organizerId", "org-1")
                        .param("q", "đánh giá")
                        .param("page", "1")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("n-1"))
                .andExpect(jsonPath("$.items[0].inboxCategory").value("INTERACTION"))
                .andExpect(jsonPath("$.items[0].aggregatedCount").value(3))
                .andExpect(jsonPath("$.items[0].groupKey").value("REVIEW_CREATED:ev-1"))
                .andExpect(jsonPath("$.total").value(15))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.unreadCount").value(4))
                .andExpect(jsonPath("$.countsByCategory.INTERACTION").value(15));

        mvc.perform(get("/api/notifications/users/owner/page")
                        .param("category", ""))
                .andExpect(status().isOk());
        verify(service).getUserNotificationsPage(aliases, InboxChannel.PUBLIC, "ALL", null, null, null, 0, 20);

        mvc.perform(get("/api/notifications/users/owner/unread-count"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unreadCount").value(4));
    }

    @Test
    void includeAdminForwardsUnifiedAdminAliasesAndPropagatesForbidden() throws Exception {
        var service = mock(NotificationService.class);
        var scopes = mock(NotificationScopeGuard.class);
        var adminAliases = Set.of("admin-1", "ADMIN");
        when(scopes.inboxAliases("admin-1", InboxChannel.PUBLIC, true)).thenReturn(adminAliases);
        when(scopes.inboxAliases("admin-1", InboxChannel.STAFF, true))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN_OWNER"));
        when(service.getUserNotificationsPage(adminAliases, InboxChannel.PUBLIC, "ALL", null, null, null, 0, 20))
                .thenReturn(new NotificationPageResponse(List.of(), 0, 20, 2L, 1, 2L, Map.of()));
        when(service.getUnreadCount(adminAliases, InboxChannel.PUBLIC)).thenReturn(new UnreadCountResponse(2L));

        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(service, scopes)).build();

        mvc.perform(get("/api/notifications/users/admin-1/page")
                        .param("channel", "PUBLIC")
                        .param("includeAdmin", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.unreadCount").value(2));

        mvc.perform(get("/api/notifications/users/admin-1/unread-count")
                        .param("channel", "PUBLIC")
                        .param("includeAdmin", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unreadCount").value(2));

        mvc.perform(get("/api/notifications/users/admin-1/page")
                        .param("channel", "STAFF")
                        .param("includeAdmin", "true"))
                .andExpect(status().isForbidden());
    }

    @Test
    void deletingAPersonalItemReturnsNoContent() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(mock(NotificationService.class), mock(NotificationScopeGuard.class))).build();

        mvc.perform(delete("/api/notifications/notification-1")).andExpect(status().isNoContent());
    }
}
