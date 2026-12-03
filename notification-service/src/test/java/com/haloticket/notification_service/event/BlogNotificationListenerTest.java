package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.enums.NotificationVisibility;
import com.haloticket.notification_service.service.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Kiểm thử consumer Kafka thông báo kiểm duyệt Blog: eventId ổn định, deep link cho Admin/BTC và lý do duyệt/từ chối/gỡ bài. */
@ExtendWith(MockitoExtension.class)
class BlogNotificationListenerTest {

    @Mock NotificationService notificationService;

    private ObjectMapper mapper;
    private BlogNotificationListener listener;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        listener = new BlogNotificationListener(mapper, notificationService);
    }

    @Test
    void submittedEventRoutesToAdminWithModerationDeepLinkAndStableEventId() throws Exception {
        String payload = """
                {"eventId":"blog:SUBMITTED:rev-1:v1","eventType":"BLOG_SUBMITTED","recipientUserId":"ADMIN",
                "postId":"post-1","revisionId":"rev-1","slug":"dem-nhac","postTitle":"Đêm nhạc mùa thu",
                "requestType":"NEW_POST","deepLink":"/admin/blog/moderation/rev-1"}
                """;

        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 1L, "post-1", payload));

        ArgumentCaptor<String> varsCaptor = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:SUBMITTED:rev-1:v1"),
                eq("ADMIN"),
                eq("BLOG_SUBMITTED"),
                eq("Bài viết Blog mới chờ kiểm duyệt"),
                org.mockito.ArgumentMatchers.contains("Đêm nhạc mùa thu"),
                varsCaptor.capture(),
                eq(NotificationVisibility.PUBLIC));

        JsonNode vars = mapper.readTree(varsCaptor.getValue());
        assertThat(vars.path("deepLink").asText()).isEqualTo("/admin/blog/moderation/rev-1");
        assertThat(vars.path("postId").asText()).isEqualTo("post-1");
        assertThat(vars.path("revisionId").asText()).isEqualTo("rev-1");
    }

    @Test
    void highRiskEventLinksToTheExactModerationRevisionInTheAdminInbox() throws Exception {
        String payload = """
                {"eventId":"blog:RISK_HIGH:rev-2","eventType":"BLOG_RISK_HIGH","recipientUserId":"ADMIN",
                "postId":"post-1","revisionId":"rev-2","versionNumber":2,"slug":"dem-nhac",
                "postTitle":"Đêm nhạc mùa thu","requestType":"EDIT","deepLink":"/blog/dem-nhac"}
                """;

        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 8L, "post-1", payload));

        ArgumentCaptor<String> variables = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:RISK_HIGH:rev-2"), eq("ADMIN"), eq("BLOG_RISK_HIGH"),
                org.mockito.ArgumentMatchers.contains("rủi ro cao"),
                org.mockito.ArgumentMatchers.contains("Đêm nhạc mùa thu"),
                variables.capture(), eq(NotificationVisibility.PUBLIC));
        JsonNode metadata = mapper.readTree(variables.getValue());
        assertThat(metadata.path("postId").asText()).isEqualTo("post-1");
        assertThat(metadata.path("revisionId").asText()).isEqualTo("rev-2");
        assertThat(metadata.path("versionNumber").asText()).isEqualTo("2");
        assertThat(metadata.path("deepLink").asText()).isEqualTo("/admin/blog/moderation/rev-2");
    }

    @ParameterizedTest
    @CsvSource({
            "org-1, rev-2, blog:RISK_HIGH:rev-2",
            "customer-1, rev-2, blog:RISK_HIGH:rev-2",
            "ADMIN, '', blog:RISK_HIGH:rev-2",
            "ADMIN, ../rev-2, blog:RISK_HIGH:rev-2",
            "ADMIN, rev-2, ''"
    })
    void highRiskEventRequiresTheAdminInboxARevisionAndAStableEventId(
            String recipientUserId, String revisionId, String eventId) throws Exception {
        String payload = """
                {"eventId":"%s","eventType":"BLOG_RISK_HIGH","recipientUserId":"%s",
                "postId":"post-1","revisionId":"%s","deepLink":"/admin/blog/moderation/rev-2"}
                """.formatted(eventId, recipientUserId, revisionId);

        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 9L, "post-1", payload));

        verifyNoInteractions(notificationService);
    }

    @Test
    void rejectedAndUnpublishedEventsPreserveReasonAndOrganizerDeepLink() throws Exception {
        String rejected = """
                {"eventId":"blog:REJECTED:rev-2:v2","eventType":"BLOG_REJECTED","recipientUserId":"org-1",
                "postId":"post-1","revisionId":"rev-2","slug":"dem-nhac","postTitle":"Đêm nhạc",
                "requestType":"EDIT","reason":"Thiếu thông tin địa điểm","deepLink":"/organizer/my-posts"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 2L, "post-1", rejected));

        ArgumentCaptor<String> msg1 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> vars1 = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:REJECTED:rev-2:v2"), eq("org-1"), eq("BLOG_REJECTED"),
                eq("Bản chỉnh sửa bài viết bị từ chối"), msg1.capture(), vars1.capture(),
                eq(NotificationVisibility.STAFF));
        assertThat(msg1.getValue()).contains("Thiếu thông tin địa điểm");
        assertThat(mapper.readTree(vars1.getValue()).path("reason").asText()).isEqualTo("Thiếu thông tin địa điểm");
        assertThat(mapper.readTree(vars1.getValue()).path("deepLink").asText()).isEqualTo("/organizer/my-posts");

        String unpublished = """
                {"eventId":"blog:UNPUBLISHED:post-1:rev-1:pv3","eventType":"BLOG_UNPUBLISHED","recipientUserId":"org-1",
                "postId":"post-1","revisionId":"rev-1","slug":"dem-nhac","postTitle":"Đêm nhạc",
                "requestType":"UNPUBLISH","reason":"Vi phạm chính sách nội dung","deepLink":"/organizer/my-posts"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 3L, "post-1", unpublished));

        ArgumentCaptor<String> msg2 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> vars2 = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:UNPUBLISHED:post-1:rev-1:pv3"), eq("org-1"), eq("BLOG_UNPUBLISHED"),
                eq("Bài viết Blog đã bị ngừng công khai"), msg2.capture(), vars2.capture(),
                eq(NotificationVisibility.STAFF));
        assertThat(msg2.getValue()).contains("Vi phạm chính sách nội dung");
        assertThat(mapper.readTree(vars2.getValue()).path("reason").asText()).isEqualTo("Vi phạm chính sách nội dung");

        String changesRequested = """
                {"eventId":"blog:CHANGES_REQUESTED:rev-2:v2","eventType":"BLOG_CHANGES_REQUESTED","recipientUserId":"org-1",
                "postId":"post-1","revisionId":"rev-2","slug":"dem-nhac","postTitle":"Đêm nhạc",
                "requestType":"EDIT","reason":"Bổ sung giờ mở cổng","deepLink":"/organizer/my-posts"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 4L, "post-1", changesRequested));

        ArgumentCaptor<String> msg3 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> vars3 = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:CHANGES_REQUESTED:rev-2:v2"), eq("org-1"), eq("BLOG_CHANGES_REQUESTED"),
                eq("Bản chỉnh sửa bài viết cần chỉnh sửa thêm"), msg3.capture(), vars3.capture(),
                eq(NotificationVisibility.STAFF));
        assertThat(msg3.getValue()).contains("Bổ sung giờ mở cổng");
        assertThat(mapper.readTree(vars3.getValue()).path("reason").asText()).isEqualTo("Bổ sung giờ mở cổng");
    }

    @Test
    void restoredAndPublishedEventsIncludeOrganizerActorAndEventRefMetadata() throws Exception {
        String restored = """
                {"eventId":"blog:RESTORED:post-1:v4","eventType":"BLOG_RESTORED","recipientUserId":"org-owner-1",
                "postId":"post-1","slug":"dem-nhac","postTitle":"Đêm nhạc mùa thu","requestType":"RESTORE",
                "occurredAt":"2026-11-30T01:00:00Z","deepLink":"/blog/dem-nhac","manageDeepLink":"/organizer/my-posts",
                "reason":"Đã xác minh lại nội dung","organizerId":"org-1","organizerName":"Halo Music",
                "eventIdRef":"ev-101","actorId":"admin-1","versionNumber":4}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 4L, "post-1", restored));

        ArgumentCaptor<String> varsRestored = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:RESTORED:post-1:v4"),
                eq("org-owner-1"),
                eq("BLOG_RESTORED"),
                eq("Bài viết Blog đã được khôi phục"),
                org.mockito.ArgumentMatchers.contains("Đêm nhạc mùa thu"),
                varsRestored.capture(),
                eq(NotificationVisibility.STAFF));
        JsonNode restoredVars = mapper.readTree(varsRestored.getValue());
        assertThat(restoredVars.path("organizerId").asText()).isEqualTo("org-1");
        assertThat(restoredVars.path("organizerName").asText()).isEqualTo("Halo Music");
        assertThat(restoredVars.path("eventIdRef").asText()).isEqualTo("ev-101");
        assertThat(restoredVars.path("actorId").asText()).isEqualTo("admin-1");
        assertThat(restoredVars.path("manageDeepLink").asText()).isEqualTo("/organizer/my-posts");
        assertThat(restoredVars.path("versionNumber").asText()).isEqualTo("4");

        String published = """
                {"eventId":"blog:PUBLISHED:post-2:v1","eventType":"BLOG_PUBLISHED","recipientUserId":"follower-1",
                "postId":"post-2","slug":"hau-truong","postTitle":"Hậu trường sân khấu","requestType":"PUBLISH",
                "occurredAt":"2026-11-30T02:00:00Z","deepLink":"/blog/hau-truong",
                "organizerId":"org-1","organizerName":"Halo Music","actorId":"org-owner-1"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 5L, "post-2", published));

        ArgumentCaptor<String> msgPublished = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> varsPublished = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("blog:PUBLISHED:post-2:v1"),
                eq("follower-1"),
                eq("BLOG_PUBLISHED"),
                eq("Bài viết Blog mới đã xuất bản"),
                msgPublished.capture(),
                varsPublished.capture(),
                eq(NotificationVisibility.PUBLIC));
        assertThat(msgPublished.getValue()).contains("Halo Music").contains("Hậu trường sân khấu");
        assertThat(mapper.readTree(varsPublished.getValue()).path("organizerId").asText()).isEqualTo("org-1");
        assertThat(mapper.readTree(varsPublished.getValue()).path("actorId").asText()).isEqualTo("org-owner-1");
    }

    @Test
    void approvedRoutesToStaffAndPerAdminSubmittedRoutesToPublic() throws Exception {
        String approved = """
                {"eventId":"blog:APPROVED:rev-3:v1","eventType":"BLOG_APPROVED","recipientUserId":"org-owner-1",
                "postId":"post-3","revisionId":"rev-3","slug":"su-kien-tet","postTitle":"Sự kiện Tết",
                "requestType":"NEW_POST","organizerId":"org-1","deepLink":"/blog/su-kien-tet"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 6L, "post-3", approved));
        verify(notificationService).publishDirectEvent(
                eq("blog:APPROVED:rev-3:v1"),
                eq("org-owner-1"),
                eq("BLOG_APPROVED"),
                eq("Bài viết Blog đã được duyệt và xuất bản"),
                org.mockito.ArgumentMatchers.contains("Sự kiện Tết"),
                org.mockito.ArgumentMatchers.anyString(),
                eq(NotificationVisibility.STAFF));

        String perAdminSubmitted = """
                {"eventId":"blog:SUBMITTED:rev-4:v1:admin-1","eventType":"BLOG_SUBMITTED","recipientUserId":"admin-1",
                "postId":"post-4","revisionId":"rev-4","slug":"cho-duyet","postTitle":"Bài chờ duyệt",
                "requestType":"NEW_POST","organizerId":"org-1","deepLink":"/admin/blog/moderation/rev-4"}
                """;
        listener.onBlogNotification(new ConsumerRecord<>("haloticket.blog.notification.v1", 0, 7L, "post-4", perAdminSubmitted));
        verify(notificationService).publishDirectEvent(
                eq("blog:SUBMITTED:rev-4:v1:admin-1"),
                eq("admin-1"),
                eq("BLOG_SUBMITTED"),
                eq("Bài viết Blog mới chờ kiểm duyệt"),
                org.mockito.ArgumentMatchers.contains("Bài chờ duyệt"),
                org.mockito.ArgumentMatchers.anyString(),
                eq(NotificationVisibility.PUBLIC));
    }
}
