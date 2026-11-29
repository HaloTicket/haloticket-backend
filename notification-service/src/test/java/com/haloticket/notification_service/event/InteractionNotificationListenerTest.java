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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Kiểm thử consumer Kafka cho 8 loại sự kiện thông báo Interaction Module. */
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
    void routesCreatorPostAndSaleNotificationsWithTheirPublicTargets() throws Exception {
        listener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 7L, "post-1", """
                {"notificationEventId":"creator-post:1","eventType":"FOLLOWED_POST_PUBLISHED","recipientUserId":"fan",
                 "organizerName":"Ân Pottery","postSlug":"new-workshop","postTitle":"Nặn chawan"}
                """));
        listener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 8L, "event-1", """
                {"notificationEventId":"creator-sale:1","eventType":"FOLLOWED_EVENT_SALE_UPCOMING","recipientUserId":"fan",
                 "organizerName":"Ân Pottery","eventId":"event-1","eventTitle":"Workshop","saleStartsAt":"2026-12-01T10:30:00Z"}
                """));
        ArgumentCaptor<String> varsCaptor = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(eq("creator-post:1"), eq("fan"), eq("FOLLOWED_POST_PUBLISHED"),
                anyString(), org.mockito.ArgumentMatchers.contains("Nặn chawan"), varsCaptor.capture());
        assertThat(mapper.readTree(varsCaptor.getValue()).path("postSlug").asText()).isEqualTo("new-workshop");
        verify(notificationService).publishDirectEvent(eq("creator-sale:1"), eq("fan"), eq("FOLLOWED_EVENT_SALE_UPCOMING"),
                anyString(), org.mockito.ArgumentMatchers.contains("Workshop"), varsCaptor.capture());
        assertThat(mapper.readTree(varsCaptor.getValue()).path("eventId").asText()).isEqualTo("event-1");
    }

    @Test
    void routesReviewCreatedAndReplyAndQuestionEventsWithStableIdAndVariables() throws Exception {
        String reviewCreated = """
                {"notificationEventId":"REVIEW_CREATED:rev-1:org-user","eventType":"REVIEW_CREATED",
                "recipientUserId":"org-user","eventId":"ev-101","eventTitle":"Concert Mùa Thu",
                "reviewId":"rev-1","organizerId":"org-1","rating":5}
                """;
        listener.onInteractionNotification(
                new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 1L, "rev-1", reviewCreated));

        ArgumentCaptor<String> varsCaptor = ArgumentCaptor.forClass(String.class);
        verify(notificationService).publishDirectEvent(
                eq("REVIEW_CREATED:rev-1:org-user"),
                eq("org-user"),
                eq("REVIEW_CREATED"),
                eq("Có đánh giá mới cho sự kiện"),
                org.mockito.ArgumentMatchers.contains("Concert Mùa Thu"),
                varsCaptor.capture());
        JsonNode vars = mapper.readTree(varsCaptor.getValue());
        assertThat(vars.path("eventId").asText()).isEqualTo("ev-101");
        assertThat(vars.path("reviewId").asText()).isEqualTo("rev-1");

        String questionReplied = """
                {"notificationEventId":"EVENT_QUESTION_REPLIED:c-2","eventType":"EVENT_QUESTION_REPLIED",
                "recipientUserId":"cust-1","eventId":"ev-101","eventTitle":"Concert Mùa Thu",
                "commentId":"c-1","replyId":"c-2"}
                """;
        listener.onInteractionNotification(
                new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 2L, "c-2", questionReplied));
        verify(notificationService).publishDirectEvent(
                eq("EVENT_QUESTION_REPLIED:c-2"),
                eq("cust-1"),
                eq("EVENT_QUESTION_REPLIED"),
                eq("Ban tổ chức đã trả lời câu hỏi"),
                org.mockito.ArgumentMatchers.contains("Concert Mùa Thu"),
                anyString());
    }

    @Test
    void routesAdminReportModerationHideAndResolutionEvents() throws Exception {
        String reportCreated = """
                {"notificationEventId":"INTERACTION_REPORT_CREATED:rep-1","eventType":"INTERACTION_REPORT_CREATED",
                "recipientUserId":"ADMIN","reportId":"rep-1","targetType":"REVIEW","targetId":"rev-1","reason":"SPAM"}
                """;
        listener.onInteractionNotification(
                new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 3L, "rep-1", reportCreated));
        verify(notificationService).publishDirectEvent(
                eq("INTERACTION_REPORT_CREATED:rep-1"),
                eq("ADMIN"),
                eq("INTERACTION_REPORT_CREATED"),
                eq("Có báo cáo nội dung tương tác mới"),
                org.mockito.ArgumentMatchers.contains("SPAM"),
                anyString());

        String hidden = """
                {"notificationEventId":"REVIEW_HIDDEN:rev-1:v1","eventType":"REVIEW_HIDDEN",
                "recipientUserId":"cust-1","eventId":"ev-1","eventTitle":"Live Show","reviewId":"rev-1","reason":"Chứa thông tin cá nhân"}
                """;
        listener.onInteractionNotification(
                new ConsumerRecord<>("haloticket.interaction.notification.v1", 0, 4L, "rev-1", hidden));
        verify(notificationService).publishDirectEvent(
                eq("REVIEW_HIDDEN:rev-1:v1"),
                eq("cust-1"),
                eq("REVIEW_HIDDEN"),
                eq("Đánh giá của bạn đã bị ẩn bởi quản trị viên"),
                org.mockito.ArgumentMatchers.contains("Chứa thông tin cá nhân"),
                anyString());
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
