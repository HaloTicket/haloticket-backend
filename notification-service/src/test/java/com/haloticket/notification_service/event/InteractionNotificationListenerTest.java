package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.enums.NotificationVisibility;
import com.haloticket.notification_service.service.NotificationService;
import com.haloticket.notification_service.service.NotificationService.GroupedContent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Kiểm thử consumer Kafka cho các sự kiện thông báo Interaction (trực tiếp và gộp theo cửa sổ). */
@ExtendWith(MockitoExtension.class)
class InteractionNotificationListenerTest {

    @Mock
    private NotificationService notificationService;

    private ObjectMapper mapper;
    private InteractionNotificationListener listener;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        listener = new InteractionNotificationListener(mapper, notificationService);
    }

    @Test
    void saleRemindersUseStableIdsAndPublicInbox() throws Exception {
        for (String type : java.util.List.of("EVENT_SALE_SOON", "EVENT_SALE_OPENED")) {
            listener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 7L, "show", """
                {"notificationEventId":"%s:show:fan","eventType":"%s","recipientUserId":"fan","eventId":"show","eventTitle":"Concert"}
                """.formatted(type, type)));
            verify(notificationService).publishDirectEvent(eq(type+":show:fan"), eq("fan"), eq(type),
                anyString(), org.mockito.ArgumentMatchers.contains("Concert"), anyString(), eq(NotificationVisibility.PUBLIC));
        }
    }

    @Test
    void routesCreatorPostAndSaleNotificationsWithTheirPublicTargets() throws Exception {
        listener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 7L, "post-1", """
                {"notificationEventId":"creator-post:1","eventType":"FOLLOWED_POST_PUBLISHED","recipientUserId":"fan",
                 "organizerId":"org-1","organizerName":"Ân Pottery","postSlug":"new-workshop","postTitle":"Nặn chawan"}
                """));
        listener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 8L, "event-1", """
                {"notificationEventId":"creator-sale:1","eventType":"FOLLOWED_EVENT_SALE_UPCOMING","recipientUserId":"fan",
                 "organizerId":"org-1","organizerName":"Ân Pottery","eventId":"event-1","eventTitle":"Workshop","saleStartsAt":"2026-12-01T10:30:00Z"}
                """));
        ArgumentCaptor<String> varsCaptor = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(eq("creator-post:1"), eq("fan"), eq("FOLLOWED_POST_PUBLISHED"),
                anyString(), org.mockito.ArgumentMatchers.contains("Nặn chawan"), varsCaptor.capture(),
                eq(NotificationVisibility.PUBLIC));
        assertThat(mapper.readTree(varsCaptor.getValue()).path("postSlug").asText()).isEqualTo("new-workshop");
        assertThat(mapper.readTree(varsCaptor.getValue()).path("organizerId").asText()).isEqualTo("org-1");
        verify(notificationService).publishDirectEvent(eq("creator-sale:1"), eq("fan"), eq("FOLLOWED_EVENT_SALE_UPCOMING"),
                anyString(), org.mockito.ArgumentMatchers.contains("Workshop"), varsCaptor.capture(),
                eq(NotificationVisibility.PUBLIC));
        assertThat(mapper.readTree(varsCaptor.getValue()).path("eventId").asText()).isEqualTo("event-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aggregatesReviewCreatedAndBlogAndQuestionEventsWithExactGroupKeys() throws Exception {
        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 1L, "rev-1", """
                {"notificationEventId":"REVIEW_CREATED:rev-1:org-user","eventType":"REVIEW_CREATED",
                "recipientUserId":"org-user","eventId":"ev-101","eventTitle":"Concert Mùa Thu",
                "reviewId":"rev-1","organizerId":"org-1","organizerName":"Halo Live","actorName":"Minh","rating":5}
                """));
        ArgumentCaptor<Map<String, String>> varsCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<BiFunction<Integer, List<String>, GroupedContent>> formatterCaptor = ArgumentCaptor.forClass(BiFunction.class);
        verify(notificationService).publishAggregatedEvent(
                eq("REVIEW_CREATED:rev-1:org-user"), eq("org-user"), eq("REVIEW_CREATED:ev-101"), eq("REVIEW_CREATED"),
                eq("org-1"), eq("Halo Live"), eq("Concert Mùa Thu"), eq("Minh"),
                varsCaptor.capture(), eq(NotificationVisibility.STAFF), formatterCaptor.capture());
        assertThat(varsCaptor.getValue()).containsEntry("eventId", "ev-101").containsEntry("reviewId", "rev-1");
        assertThat(formatterCaptor.getValue().apply(1, List.of("Minh")).message()).contains("5 sao").contains("Concert Mùa Thu");
        assertThat(formatterCaptor.getValue().apply(3, List.of("Minh", "Lan")).title()).contains("3");

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 2L, "c-1", """
                {"notificationEventId":"BLOG_COMMENT_CREATED:c-1","eventType":"BLOG_COMMENT_CREATED",
                "recipientUserId":"author-1","postId":"post-9","postSlug":"bai-viet","postTitle":"Hậu trường",
                "commentId":"c-1","actorId":"u-2","actorName":"Lan"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("BLOG_COMMENT_CREATED:c-1"), eq("author-1"), eq("BLOG_COMMENT_CREATED:post-9"), eq("BLOG_COMMENT_CREATED"),
                isNull(), isNull(), eq("Hậu trường"), eq("Lan"), anyMap(),
                eq(NotificationVisibility.PUBLIC), org.mockito.ArgumentMatchers.any());

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 20L, "c-org", """
                {"notificationEventId":"BLOG_COMMENT_CREATED:c-org","eventType":"BLOG_COMMENT_CREATED",
                "recipientUserId":"org-owner-1","organizerId":"org-1","organizerName":"Halo Live",
                "postId":"post-10","postSlug":"su-kien","postTitle":"Sự kiện","commentId":"c-org","actorId":"u-2","actorName":"Lan"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("BLOG_COMMENT_CREATED:c-org"), eq("org-owner-1"), eq("BLOG_COMMENT_CREATED:post-10"), eq("BLOG_COMMENT_CREATED"),
                eq("org-1"), eq("Halo Live"), eq("Sự kiện"), eq("Lan"), anyMap(),
                eq(NotificationVisibility.STAFF), org.mockito.ArgumentMatchers.any());

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 3L, "c-2", """
                {"notificationEventId":"BLOG_COMMENT_REPLIED:c-2","eventType":"BLOG_COMMENT_REPLIED",
                "recipientUserId":"u-1","postId":"post-9","commentId":"c-1","parentCommentId":"c-1","replyId":"c-2","actorName":"Hà"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("BLOG_COMMENT_REPLIED:c-2"), eq("u-1"), eq("BLOG_COMMENT_REPLIED:c-1"), eq("BLOG_COMMENT_REPLIED"),
                isNull(), isNull(), isNull(), eq("Hà"), anyMap(),
                eq(NotificationVisibility.PUBLIC), org.mockito.ArgumentMatchers.any());

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 4L, "c-1", """
                {"notificationEventId":"BLOG_COMMENT_LIKED:c-1:u-3","eventType":"BLOG_COMMENT_LIKED",
                "recipientUserId":"u-1","postId":"post-9","commentId":"c-1","actorName":"Vy"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("BLOG_COMMENT_LIKED:c-1:u-3"), eq("u-1"), eq("BLOG_COMMENT_LIKED:c-1"), eq("BLOG_COMMENT_LIKED"),
                isNull(), isNull(), isNull(), eq("Vy"), anyMap(),
                eq(NotificationVisibility.PUBLIC), org.mockito.ArgumentMatchers.any());

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 5L, "rev-1", """
                {"notificationEventId":"REVIEW_HELPFUL:rev-1:u-4","eventType":"REVIEW_HELPFUL",
                "recipientUserId":"reviewer-1","eventId":"ev-101","eventTitle":"Concert Mùa Thu","reviewId":"rev-1","actorName":"Tú"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("REVIEW_HELPFUL:rev-1:u-4"), eq("reviewer-1"), eq("REVIEW_HELPFUL:rev-1"), eq("REVIEW_HELPFUL"),
                isNull(), isNull(), eq("Concert Mùa Thu"), eq("Tú"), anyMap(),
                eq(NotificationVisibility.PUBLIC), org.mockito.ArgumentMatchers.any());

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 6L, "q-1", """
                {"notificationEventId":"EVENT_QUESTION_CREATED:q-1","eventType":"EVENT_QUESTION_CREATED",
                "recipientUserId":"org-user","eventId":"ev-101","eventTitle":"Concert Mùa Thu","commentId":"q-1","actorName":"Nam"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("EVENT_QUESTION_CREATED:q-1"), eq("org-user"), eq("EVENT_QUESTION_CREATED:ev-101"), eq("EVENT_QUESTION_CREATED"),
                isNull(), isNull(), eq("Concert Mùa Thu"), eq("Nam"), anyMap(),
                eq(NotificationVisibility.STAFF), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void questionReplyRoutesOfficialAsDirectAndNonOfficialAsAggregated() throws Exception {
        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 1L, "r-1", """
                {"notificationEventId":"EVENT_QUESTION_REPLIED:r-1","eventType":"EVENT_QUESTION_REPLIED",
                "recipientUserId":"cust-1","eventId":"ev-101","eventTitle":"Concert Mùa Thu",
                "commentId":"c-1","replyId":"r-1","official":"true"}
                """));
        verify(notificationService).publishDirectEvent(
                eq("EVENT_QUESTION_REPLIED:r-1"),
                eq("cust-1"),
                eq("EVENT_QUESTION_REPLIED"),
                eq("Ban tổ chức đã trả lời câu hỏi"),
                org.mockito.ArgumentMatchers.contains("Concert Mùa Thu"),
                anyString(),
                eq(NotificationVisibility.PUBLIC));

        listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 2L, "r-2", """
                {"notificationEventId":"EVENT_QUESTION_REPLIED:r-2","eventType":"EVENT_QUESTION_REPLIED",
                "recipientUserId":"cust-1","eventId":"ev-101","eventTitle":"Concert Mùa Thu",
                "commentId":"c-1","replyId":"r-2","official":"false","actorName":"Khánh"}
                """));
        verify(notificationService).publishAggregatedEvent(
                eq("EVENT_QUESTION_REPLIED:r-2"), eq("cust-1"), eq("EVENT_QUESTION_REPLIED:c-1"), eq("EVENT_QUESTION_REPLIED"),
                isNull(), isNull(), eq("Concert Mùa Thu"), eq("Khánh"), anyMap(),
                eq(NotificationVisibility.PUBLIC), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void routesAdminReportWithoutLeakingPrivateFieldsAndHandlesModerationDirectEvents() throws Exception {
        String reportCreated = """
                {"notificationEventId":"INTERACTION_REPORT_CREATED:rep-1","eventType":"INTERACTION_REPORT_CREATED",
                "recipientUserId":"ADMIN","reportId":"rep-1","targetType":"REVIEW","targetId":"rev-1","reason":"SPAM",
                "actorId":"u-reporter","actorName":"secret.user@example.com","eventTitle":"Private Event 0909123456"}
                """;
        listener.onInteractionNotification(
                new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 3L, "rep-1", reportCreated));
        ArgumentCaptor<String> reportMsg = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> reportVars = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("INTERACTION_REPORT_CREATED:rep-1"),
                eq("ADMIN"),
                eq("INTERACTION_REPORT_CREATED"),
                eq("Có báo cáo nội dung tương tác mới"),
                reportMsg.capture(),
                reportVars.capture(),
                eq(NotificationVisibility.PUBLIC));
        assertThat(reportMsg.getValue()).contains("SPAM").doesNotContain("secret.user@example.com").doesNotContain("0909123456");
        JsonNode reportNode = mapper.readTree(reportVars.getValue());
        assertThat(reportNode.has("actorName")).isFalse();
        assertThat(reportNode.has("actorId")).isFalse();
        assertThat(reportNode.has("eventTitle")).isFalse();
        assertThat(reportNode.path("reportId").asText()).isEqualTo("rep-1");

        for (Object[] directCase : new Object[][]{
                {"REVIEW_HIDDEN", "Đánh giá của bạn đã bị ẩn bởi quản trị viên", "USER", NotificationVisibility.PUBLIC},
                {"REVIEW_RESTORED", "Đánh giá của bạn đã được khôi phục", "USER", NotificationVisibility.PUBLIC},
                {"REVIEW_REPLY_HIDDEN", "Phản hồi đánh giá đã bị ẩn", "ORGANIZER", NotificationVisibility.STAFF},
                {"REVIEW_REPLY_RESTORED", "Phản hồi đánh giá đã được khôi phục", "ORGANIZER", NotificationVisibility.STAFF},
                {"COMMENT_HIDDEN", "Bình luận của bạn đã bị ẩn", "USER", NotificationVisibility.PUBLIC},
                {"COMMENT_RESTORED", "Bình luận của bạn đã được khôi phục", "USER", NotificationVisibility.PUBLIC},
                {"COMMENT_HIDDEN", "Bình luận của bạn đã bị ẩn", "ORGANIZER", NotificationVisibility.STAFF},
                {"COMMENT_RESTORED", "Bình luận của bạn đã được khôi phục", "ORGANIZER", NotificationVisibility.STAFF},
                {"REVIEW_REPLIED", "Ban tổ chức đã phản hồi đánh giá", "USER", NotificationVisibility.PUBLIC},
                {"REVIEW_ELIGIBLE_REMINDER", "Chia sẻ trải nghiệm sự kiện của bạn", "USER", NotificationVisibility.PUBLIC},
                {"REPORT_RESOLVED", "Báo cáo vi phạm của bạn đã được xử lý", "USER", NotificationVisibility.PUBLIC}
        }) {
            String eventType = (String) directCase[0];
            String expectedTitle = (String) directCase[1];
            String authorType = (String) directCase[2];
            NotificationVisibility expectedVisibility = (NotificationVisibility) directCase[3];
            String eventId = eventType + ":" + authorType + ":1";
            String payload = """
                    {"notificationEventId":"%s","eventType":"%s","recipientUserId":"cust-1",
                    "eventId":"ev-1","eventTitle":"Live Show","postId":"p-1","postTitle":"Bài viết",
                    "reviewId":"rev-1","commentId":"c-1","reason":"Vi phạm","authorType":"%s"}
                    """.formatted(eventId, eventType, authorType);
            listener.onInteractionNotification(new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 4L, "k", payload));
            verify(notificationService).publishDirectEvent(
                    eq(eventId), eq("cust-1"), eq(eventType), eq(expectedTitle), anyString(), anyString(),
                    eq(expectedVisibility));
        }
    }

    @Test
    void skipsMalformedOrUnsupportedEventsSafely() throws Exception {
        listener.onInteractionNotification(new ConsumerRecord<>(
                "haloticket.interaction.notification.v1", 0, 5L, "bad",
                "{\"eventType\":\"UNKNOWN_EVENT\",\"recipientUserId\":\"u-1\"}"));
        listener.onInteractionNotification(new ConsumerRecord<>(
                "haloticket.interaction.notification.v1", 0, 6L, "missing",
                "{\"eventType\":\"REVIEW_CREATED\"}"));

        verifyNoInteractions(notificationService);
    }
}
