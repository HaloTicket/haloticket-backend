package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.service.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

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
                varsCaptor.capture());

        JsonNode vars = mapper.readTree(varsCaptor.getValue());
        assertThat(vars.path("deepLink").asText()).isEqualTo("/admin/blog/moderation/rev-1");
        assertThat(vars.path("postId").asText()).isEqualTo("post-1");
        assertThat(vars.path("revisionId").asText()).isEqualTo("rev-1");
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
                eq("Bản chỉnh sửa bài viết bị từ chối"), msg1.capture(), vars1.capture());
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
                eq("Bài viết Blog đã bị ngừng công khai"), msg2.capture(), vars2.capture());
        assertThat(msg2.getValue()).contains("Vi phạm chính sách nội dung");
        assertThat(mapper.readTree(vars2.getValue()).path("reason").asText()).isEqualTo("Vi phạm chính sách nội dung");
    }
}
