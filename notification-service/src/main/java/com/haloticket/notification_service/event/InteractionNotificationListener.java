package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Consumer Kafka nhận sự kiện thông báo Interaction (Review, Hỏi đáp sự kiện, Báo cáo, Kiểm duyệt)
 * từ {@code event-service} và lưu vào MongoDB + STOMP qua {@link NotificationService}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class InteractionNotificationListener {

    private final ObjectMapper objectMapper;
    private final NotificationService notificationService;

    @KafkaListener(
            topics = "${notification.kafka.interaction-topic:haloticket.interaction.notification.v1}",
            groupId = "${notification.kafka.interaction-group:notification-service-interaction}")
    public void onInteractionNotification(ConsumerRecord<String, String> record) throws Exception {
        if (record == null || record.value() == null || record.value().isBlank()) {
            return;
        }
        JsonNode node = objectMapper.readTree(record.value());
        String notifEventId = text(node, "notificationEventId");
        String eventType = text(node, "eventType");
        String recipientUserId = text(node, "recipientUserId");
        if (eventType.isBlank() || recipientUserId.isBlank()) {
            log.warn("Bỏ qua sự kiện thông báo Interaction thiếu trường bắt buộc tại offset {}", record.offset());
            return;
        }
        String stableEventId = notifEventId.isBlank() ? DirectNotificationEventKey.kafkaRecordKey(record) : notifEventId;

        String targetEventId = text(node, "eventId");
        String eventTitle = text(node, "eventTitle");
        String safeEventTitle = eventTitle.isBlank() ? "sự kiện" : eventTitle;
        String reviewId = text(node, "reviewId");
        String replyId = text(node, "replyId");
        String commentId = text(node, "commentId");
        String reportId = text(node, "reportId");
        String organizerId = text(node, "organizerId");
        String organizerName = text(node, "organizerName");
        String postSlug = text(node, "postSlug");
        String postTitle = text(node, "postTitle");
        String targetType = text(node, "targetType");
        String targetId = text(node, "targetId");
        String reason = text(node, "reason");
        String action = text(node, "action");
        String note = text(node, "note");
        String rating = text(node, "rating");

        String title;
        String message;
        switch (eventType) {
            case "FOLLOWED_POST_PUBLISHED" -> {
                title = "Bài viết mới từ hồ sơ bạn theo dõi";
                message = organizerName + " vừa đăng bài “" + postTitle + "”.";
            }
            case "FOLLOWED_EVENT_SALE_UPCOMING" -> {
                title = "Sắp mở bán vé";
                message = "“" + safeEventTitle + "” của " + organizerName + " sẽ mở bán trong vòng 24 giờ.";
            }
            case "REVIEW_CREATED" -> {
                title = "Có đánh giá mới cho sự kiện";
                String stars = rating.isBlank() ? "" : (" (" + rating + " sao)");
                message = "Khách hàng vừa gửi đánh giá mới" + stars + " cho sự kiện \"" + safeEventTitle + "\".";
            }
            case "REVIEW_REPLIED" -> {
                title = "Ban tổ chức đã phản hồi đánh giá";
                message = "Ban tổ chức vừa phản hồi đánh giá của bạn về sự kiện \"" + safeEventTitle + "\".";
            }
            case "EVENT_QUESTION_CREATED" -> {
                title = "Có câu hỏi mới từ khách hàng";
                message = "Một khách hàng vừa đặt câu hỏi tại mục Hỏi đáp của sự kiện \"" + safeEventTitle + "\".";
            }
            case "EVENT_QUESTION_REPLIED" -> {
                title = "Ban tổ chức đã trả lời câu hỏi";
                message = "Ban tổ chức vừa trả lời câu hỏi của bạn tại sự kiện \"" + safeEventTitle + "\".";
            }
            case "INTERACTION_REPORT_CREATED" -> {
                title = "Có báo cáo nội dung tương tác mới";
                message = "Người dùng đã báo cáo nội dung " + targetType + " với lý do: " + (reason.isBlank() ? "VI_PHẠM" : reason) + ".";
            }
            case "REVIEW_HIDDEN" -> {
                title = "Đánh giá của bạn đã bị ẩn bởi quản trị viên";
                StringBuilder sb = new StringBuilder("Đánh giá của bạn cho sự kiện \"" + safeEventTitle + "\" đã bị ẩn khỏi hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            case "REPORT_RESOLVED" -> {
                title = "Báo cáo vi phạm của bạn đã được xử lý";
                String outcomeText = "HIDE_CONTENT".equalsIgnoreCase(action)
                        ? "Quản trị viên đã ẩn nội dung vi phạm theo báo cáo của bạn."
                        : "Quản trị viên đã xem xét và đóng báo cáo của bạn.";
                message = !note.isBlank() ? outcomeText + " Ghi chú: " + note : outcomeText;
            }
            case "REVIEW_ELIGIBLE_REMINDER" -> {
                title = "Chia sẻ trải nghiệm sự kiện của bạn";
                message = "Sự kiện \"" + safeEventTitle + "\" đã kết thúc. Hãy để lại đánh giá để giúp cộng đồng và Ban tổ chức.";
            }
            default -> {
                log.warn("Bỏ qua loại sự kiện thông báo Interaction không hỗ trợ: {}", eventType);
                return;
            }
        }

        Map<String, String> variables = new LinkedHashMap<>();
        if (!targetEventId.isBlank()) variables.put("eventId", targetEventId);
        if (!organizerId.isBlank()) variables.put("organizerId", organizerId);
        if (!postSlug.isBlank()) variables.put("postSlug", postSlug);
        String saleStartsAt = text(node, "saleStartsAt");
        if (!saleStartsAt.isBlank()) variables.put("saleStartsAt", saleStartsAt);
        if (!reviewId.isBlank()) variables.put("reviewId", reviewId);
        if (!replyId.isBlank()) variables.put("replyId", replyId);
        if (!commentId.isBlank()) variables.put("commentId", commentId);
        if (!reportId.isBlank()) variables.put("reportId", reportId);
        if (!targetType.isBlank()) variables.put("targetType", targetType);
        if (!targetId.isBlank()) variables.put("targetId", targetId);
        if (!reason.isBlank()) variables.put("reason", reason);
        if (!action.isBlank()) variables.put("action", action);

        String variablesJson = objectMapper.writeValueAsString(variables);
        notificationService.publishDirectEvent(stableEventId, recipientUserId, eventType, title, message, variablesJson);
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? "" : child.asText("").trim();
    }
}
