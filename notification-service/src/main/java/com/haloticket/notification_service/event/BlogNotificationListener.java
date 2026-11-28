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
 * Consumer Kafka nhận sự kiện thông báo kiểm duyệt Blog từ {@code event-service} (qua outbox) và lưu vào hạ tầng
 * MongoDB + STOMP hiện có của {@code notification-service}. Sử dụng {@code eventId} ổn định từ payload để chống trùng lặp.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BlogNotificationListener {

    private final ObjectMapper objectMapper;
    private final NotificationService notificationService;

    @KafkaListener(
            topics = "${notification.kafka.blog-topic:haloticket.blog.notification.v1}",
            groupId = "${notification.kafka.blog-group:notification-service-blog}")
    public void onBlogNotification(ConsumerRecord<String, String> record) throws Exception {
        JsonNode node = objectMapper.readTree(record.value());
        String eventId = text(node, "eventId");
        String eventType = text(node, "eventType");
        String recipientUserId = text(node, "recipientUserId");
        String postId = text(node, "postId");
        if (eventType.isBlank() || recipientUserId.isBlank() || postId.isBlank()) {
            log.warn("Bỏ qua sự kiện thông báo Blog thiếu trường bắt buộc tại offset {}", record.offset());
            return;
        }
        String stableEventId = eventId.isBlank() ? DirectNotificationEventKey.kafkaRecordKey(record) : eventId;

        String revisionId = text(node, "revisionId");
        String slug = text(node, "slug");
        String postTitle = text(node, "postTitle");
        String requestType = text(node, "requestType");
        String reason = text(node, "reason");
        String deepLink = text(node, "deepLink");
        String manageDeepLink = text(node, "manageDeepLink");

        String safeTitle = postTitle.isBlank() ? "Bài viết Blog" : postTitle;
        boolean isEdit = "EDIT".equalsIgnoreCase(requestType);

        String title;
        String message;
        switch (eventType) {
            case "BLOG_SUBMITTED" -> {
                title = isEdit ? "Bản chỉnh sửa Blog chờ kiểm duyệt" : "Bài viết Blog mới chờ kiểm duyệt";
                message = (isEdit ? "Ban tổ chức đã gửi bản chỉnh sửa cho bài \"" : "Ban tổ chức đã gửi bài viết mới \"")
                        + safeTitle + "\" chờ kiểm duyệt.";
            }
            case "BLOG_APPROVED" -> {
                title = isEdit ? "Bản chỉnh sửa bài viết đã được duyệt" : "Bài viết Blog đã được duyệt và xuất bản";
                StringBuilder sb = new StringBuilder(isEdit
                        ? "Bản chỉnh sửa của bài \"" + safeTitle + "\" đã được phê duyệt và cập nhật công khai."
                        : "Bài viết \"" + safeTitle + "\" đã được phê duyệt và xuất bản công khai.");
                if (!reason.isBlank()) sb.append(" Ghi chú: ").append(reason);
                message = sb.toString();
            }
            case "BLOG_REJECTED" -> {
                title = isEdit ? "Bản chỉnh sửa bài viết bị từ chối" : "Bài viết Blog bị từ chối";
                StringBuilder sb = new StringBuilder(isEdit
                        ? "Bản chỉnh sửa của bài \"" + safeTitle + "\" chưa được phê duyệt."
                        : "Bài viết \"" + safeTitle + "\" chưa được phê duyệt.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            case "BLOG_UNPUBLISHED" -> {
                title = "Bài viết Blog đã bị ngừng công khai";
                StringBuilder sb = new StringBuilder("Bài viết \"" + safeTitle + "\" đã được gỡ khỏi hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            default -> {
                log.warn("Bỏ qua loại sự kiện thông báo Blog không hỗ trợ: {}", eventType);
                return;
            }
        }

        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("postId", postId);
        if (!revisionId.isBlank()) variables.put("revisionId", revisionId);
        if (!slug.isBlank()) variables.put("slug", slug);
        if (!requestType.isBlank()) variables.put("requestType", requestType);
        if (!reason.isBlank()) variables.put("reason", reason);
        if (!deepLink.isBlank()) variables.put("deepLink", deepLink);
        if (!manageDeepLink.isBlank()) variables.put("manageDeepLink", manageDeepLink);

        String variablesJson = objectMapper.writeValueAsString(variables);
        notificationService.publishDirectEvent(stableEventId, recipientUserId, eventType, title, message, variablesJson);
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? "" : child.asText("").trim();
    }
}
