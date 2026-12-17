package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.enums.NotificationVisibility;
import com.haloticket.notification_service.service.NotificationService;
import com.haloticket.notification_service.service.NotificationService.GroupedContent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Consumer Kafka nhận sự kiện thông báo Interaction (Bình luận Blog, Review, Hỏi đáp sự kiện, Báo cáo, Kiểm duyệt)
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

        String occurredAt = text(node, "occurredAt");
        String actorId = text(node, "actorId");
        String actorName = text(node, "actorName");
        String targetEventId = text(node, "eventId");
        String eventTitle = text(node, "eventTitle");
        String safeEventTitle = eventTitle.isBlank() ? "sự kiện" : eventTitle;
        String organizerId = text(node, "organizerId");
        String organizerName = text(node, "organizerName");
        String postId = text(node, "postId");
        String postSlug = text(node, "postSlug");
        String postTitle = text(node, "postTitle");
        String safePostTitle = postTitle.isBlank() ? "bài viết" : postTitle;
        String saleStartsAt = text(node, "saleStartsAt");
        String reviewId = text(node, "reviewId");
        String replyId = text(node, "replyId");
        String commentId = text(node, "commentId");
        String parentCommentId = text(node, "parentCommentId");
        String reportId = text(node, "reportId");
        String targetType = text(node, "targetType");
        String targetId = text(node, "targetId");
        String reason = text(node, "reason");
        String action = text(node, "action");
        String note = text(node, "note");
        String rating = text(node, "rating");
        String official = text(node, "official");
        String authorType = text(node, "authorType");
        boolean isOfficial = "true".equalsIgnoreCase(official);

        if ("INTERACTION_REPORT_CREATED".equals(eventType)) {
            String safeTargetType = targetType.isBlank() ? "tương tác" : targetType;
            String title = "Có báo cáo nội dung tương tác mới";
            String message = "Người dùng đã báo cáo nội dung " + safeTargetType
                    + " với lý do: " + (reason.isBlank() ? "VI_PHẠM" : reason) + ".";
            Map<String, String> adminVariables = new LinkedHashMap<>();
            if (!reportId.isBlank()) adminVariables.put("reportId", reportId);
            if (!targetType.isBlank()) adminVariables.put("targetType", targetType);
            if (!targetId.isBlank()) adminVariables.put("targetId", targetId);
            if (!reason.isBlank()) adminVariables.put("reason", reason);
            notificationService.publishDirectEvent(
                    stableEventId,
                    recipientUserId,
                    eventType,
                    title,
                    message,
                    objectMapper.writeValueAsString(adminVariables),
                    NotificationVisibility.PUBLIC);
            return;
        }

        NotificationVisibility visibility = resolveVisibility(eventType, organizerId, authorType);
        Map<String, String> variables = buildVariables(
                occurredAt, actorId, actorName, targetEventId, eventTitle, organizerId, organizerName,
                postId, postSlug, postTitle, saleStartsAt, reviewId, replyId, commentId, parentCommentId,
                reportId, targetType, targetId, reason, action, note, rating, official, authorType);

        String groupKey = resolveGroupKey(eventType, isOfficial, postId, commentId, targetEventId, reviewId, stableEventId);
        if (groupKey != null) {
            String resolvedTitle = !eventTitle.isBlank() ? eventTitle : (!postTitle.isBlank() ? postTitle : null);
            notificationService.publishAggregatedEvent(
                    stableEventId,
                    recipientUserId,
                    groupKey,
                    eventType,
                    blankToNull(organizerId),
                    blankToNull(organizerName),
                    resolvedTitle,
                    blankToNull(actorName),
                    variables,
                    visibility,
                    (count, actors) -> formatAggregated(eventType, count, actors, safePostTitle, safeEventTitle, rating)
            );
            return;
        }

        String title;
        String message;
        switch (eventType) {
            case "FOLLOWED_POST_PUBLISHED" -> {
                title = "Bài viết mới từ hồ sơ bạn theo dõi";
                String publisher = organizerName.isBlank() ? "Hồ sơ bạn theo dõi" : organizerName;
                message = publisher + " vừa đăng bài “" + safePostTitle + "”.";
            }
            case "FOLLOWED_EVENT_SALE_UPCOMING" -> {
                title = "Sắp mở bán vé";
                String organizerSuffix = organizerName.isBlank() ? "" : (" của " + organizerName);
                message = "“" + safeEventTitle + "”" + organizerSuffix + " sẽ mở bán trong vòng 24 giờ.";
            }
            case "REVIEW_REPLIED" -> {
                title = "Ban tổ chức đã phản hồi đánh giá";
                message = "Ban tổ chức vừa phản hồi đánh giá của bạn về sự kiện \"" + safeEventTitle + "\".";
            }
            case "EVENT_QUESTION_REPLIED" -> {
                // Chỉ đi vào nhánh này khi official == "true"
                title = "Ban tổ chức đã trả lời câu hỏi";
                message = "Ban tổ chức vừa trả lời câu hỏi của bạn tại sự kiện \"" + safeEventTitle + "\".";
            }
            case "REVIEW_HIDDEN" -> {
                title = "Đánh giá của bạn đã bị ẩn bởi quản trị viên";
                StringBuilder sb = new StringBuilder("Đánh giá của bạn cho sự kiện \"" + safeEventTitle + "\" đã bị ẩn khỏi hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            case "REVIEW_RESTORED" -> {
                title = "Đánh giá của bạn đã được khôi phục";
                StringBuilder sb = new StringBuilder("Đánh giá của bạn cho sự kiện \"" + safeEventTitle + "\" đã được khôi phục hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Ghi chú: ").append(reason);
                message = sb.toString();
            }
            case "REVIEW_REPLY_HIDDEN" -> {
                title = "Phản hồi đánh giá đã bị ẩn";
                StringBuilder sb = new StringBuilder("Phản hồi của bạn cho đánh giá tại sự kiện \"" + safeEventTitle + "\" đã bị ẩn bởi quản trị viên.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            case "REVIEW_REPLY_RESTORED" -> {
                title = "Phản hồi đánh giá đã được khôi phục";
                StringBuilder sb = new StringBuilder("Phản hồi của bạn cho đánh giá tại sự kiện \"" + safeEventTitle + "\" đã được khôi phục hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Ghi chú: ").append(reason);
                message = sb.toString();
            }
            case "COMMENT_HIDDEN" -> {
                title = "Bình luận của bạn đã bị ẩn";
                StringBuilder sb = new StringBuilder("Bình luận của bạn" + commentContext(postId, postTitle, targetEventId, eventTitle)
                        + " đã bị ẩn bởi quản trị viên.");
                if (!reason.isBlank()) sb.append(" Lý do: ").append(reason);
                message = sb.toString();
            }
            case "COMMENT_RESTORED" -> {
                title = "Bình luận của bạn đã được khôi phục";
                StringBuilder sb = new StringBuilder("Bình luận của bạn" + commentContext(postId, postTitle, targetEventId, eventTitle)
                        + " đã được khôi phục hiển thị công khai.");
                if (!reason.isBlank()) sb.append(" Ghi chú: ").append(reason);
                message = sb.toString();
            }
            case "REPORT_RESOLVED" -> {
                title = "Báo cáo vi phạm của bạn đã được xử lý";
                String outcomeText = "HIDE_CONTENT".equalsIgnoreCase(action)
                        ? "Quản trị viên đã ẩn nội dung vi phạm theo báo cáo của bạn."
                        : "Quản trị viên đã xem xét và đóng báo cáo của bạn.";
                message = !note.isBlank() ? outcomeText + " Ghi chú: " + note : outcomeText;
            }
            case "EVENT_SALE_SOON" -> {
                title = "Sắp mở bán vé";
                message = safeEventTitle + " sẽ mở bán trong vòng 15 phút tới.";
            }
            case "EVENT_SALE_OPENED" -> {
                title = "Vé đã mở bán";
                message = safeEventTitle + " đã mở bán. Bạn có thể chọn vé ngay.";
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

        String variablesJson = objectMapper.writeValueAsString(variables);
        notificationService.publishDirectEvent(
                stableEventId, recipientUserId, eventType, title, message, variablesJson, visibility);
    }

    private static NotificationVisibility resolveVisibility(String eventType, String organizerId, String authorType) {
        return switch (eventType) {
            case "REVIEW_CREATED", "EVENT_QUESTION_CREATED", "REVIEW_REPLY_HIDDEN", "REVIEW_REPLY_RESTORED" ->
                    NotificationVisibility.STAFF;
            case "BLOG_COMMENT_CREATED" ->
                    !organizerId.isBlank() ? NotificationVisibility.STAFF : NotificationVisibility.PUBLIC;
            case "COMMENT_HIDDEN", "COMMENT_RESTORED" ->
                    "ORGANIZER".equalsIgnoreCase(authorType) ? NotificationVisibility.STAFF : NotificationVisibility.PUBLIC;
            default -> NotificationVisibility.PUBLIC;
        };
    }

    private static String resolveGroupKey(
            String eventType,
            boolean isOfficial,
            String postId,
            String commentId,
            String eventId,
            String reviewId,
            String fallbackId
    ) {
        return switch (eventType) {
            case "BLOG_COMMENT_CREATED" -> "BLOG_COMMENT_CREATED:" + (postId.isBlank() ? fallbackId : postId);
            case "BLOG_COMMENT_REPLIED" -> "BLOG_COMMENT_REPLIED:" + (commentId.isBlank() ? fallbackId : commentId);
            case "BLOG_COMMENT_LIKED" -> "BLOG_COMMENT_LIKED:" + (commentId.isBlank() ? fallbackId : commentId);
            case "REVIEW_CREATED" -> "REVIEW_CREATED:" + (eventId.isBlank() ? fallbackId : eventId);
            case "REVIEW_HELPFUL" -> "REVIEW_HELPFUL:" + (reviewId.isBlank() ? fallbackId : reviewId);
            case "EVENT_QUESTION_CREATED" -> "EVENT_QUESTION_CREATED:" + (eventId.isBlank() ? fallbackId : eventId);
            case "EVENT_QUESTION_REPLIED" -> isOfficial
                    ? null
                    : "EVENT_QUESTION_REPLIED:" + (commentId.isBlank() ? fallbackId : commentId);
            default -> null;
        };
    }

    private static GroupedContent formatAggregated(
            String eventType,
            int count,
            List<String> actors,
            String safePostTitle,
            String safeEventTitle,
            String rating
    ) {
        String singleActor = actors == null || actors.isEmpty() ? null : actors.getFirst();
        return switch (eventType) {
            case "BLOG_COMMENT_CREATED" -> new GroupedContent(
                    count == 1 ? "Có bình luận mới trên bài viết" : "Có " + count + " bình luận mới trên bài viết",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một độc giả") + " vừa bình luận về bài viết \"" + safePostTitle + "\"."
                            : actorSummary(count, actors, "độc giả") + " vừa bình luận về bài viết \"" + safePostTitle + "\"."
            );
            case "BLOG_COMMENT_REPLIED" -> new GroupedContent(
                    count == 1 ? "Có phản hồi mới cho bình luận của bạn" : "Có " + count + " phản hồi mới cho bình luận của bạn",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một người dùng") + " đã trả lời bình luận của bạn trên bài viết \"" + safePostTitle + "\"."
                            : actorSummary(count, actors, "người dùng") + " đã trả lời bình luận của bạn trên bài viết \"" + safePostTitle + "\"."
            );
            case "BLOG_COMMENT_LIKED" -> new GroupedContent(
                    count == 1 ? "Bình luận của bạn có lượt thích mới" : "Bình luận của bạn có " + count + " lượt thích mới",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một người dùng") + " đã thích bình luận của bạn trên bài viết \"" + safePostTitle + "\"."
                            : actorSummary(count, actors, "người dùng") + " đã thích bình luận của bạn trên bài viết \"" + safePostTitle + "\"."
            );
            case "REVIEW_CREATED" -> {
                String stars = count == 1 && !rating.isBlank() ? (" (" + rating + " sao)") : "";
                yield new GroupedContent(
                        count == 1 ? "Có đánh giá mới cho sự kiện" : "Có " + count + " đánh giá mới cho sự kiện",
                        count == 1
                                ? (singleActor != null ? singleActor : "Khách hàng") + " vừa gửi đánh giá mới" + stars + " cho sự kiện \"" + safeEventTitle + "\"."
                                : actorSummary(count, actors, "khách hàng") + " vừa gửi " + count + " đánh giá mới cho sự kiện \"" + safeEventTitle + "\"."
                );
            }
            case "REVIEW_HELPFUL" -> new GroupedContent(
                    count == 1 ? "Đánh giá của bạn được đánh dấu hữu ích" : "Đánh giá của bạn có " + count + " lượt hữu ích mới",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một người dùng") + " thấy đánh giá của bạn về \"" + safeEventTitle + "\" là hữu ích."
                            : actorSummary(count, actors, "người dùng") + " thấy đánh giá của bạn về \"" + safeEventTitle + "\" là hữu ích."
            );
            case "EVENT_QUESTION_CREATED" -> new GroupedContent(
                    count == 1 ? "Có câu hỏi mới từ khách hàng" : "Có " + count + " câu hỏi mới từ khách hàng",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một khách hàng") + " vừa đặt câu hỏi tại mục Hỏi đáp của sự kiện \"" + safeEventTitle + "\"."
                            : actorSummary(count, actors, "khách hàng") + " vừa đặt " + count + " câu hỏi tại mục Hỏi đáp của sự kiện \"" + safeEventTitle + "\"."
            );
            case "EVENT_QUESTION_REPLIED" -> new GroupedContent(
                    count == 1 ? "Có phản hồi mới cho câu hỏi của bạn" : "Có " + count + " phản hồi mới cho câu hỏi của bạn",
                    count == 1
                            ? (singleActor != null ? singleActor : "Một người dùng") + " vừa trả lời câu hỏi của bạn tại sự kiện \"" + safeEventTitle + "\"."
                            : actorSummary(count, actors, "người dùng") + " vừa trả lời câu hỏi của bạn tại sự kiện \"" + safeEventTitle + "\"."
            );
            default -> throw new IllegalStateException("Unexpected aggregated eventType: " + eventType);
        };
    }

    private static String actorSummary(int count, List<String> actors, String noun) {
        if (actors != null && !actors.isEmpty()) {
            int others = count - 1;
            if (others > 0) {
                return actors.getFirst() + " và " + others + " người khác";
            }
            return actors.getFirst();
        }
        return count + " " + noun;
    }

    private static String commentContext(String postId, String postTitle, String eventId, String eventTitle) {
        if (!postTitle.isBlank()) {
            return " trên bài viết \"" + postTitle + "\"";
        }
        if (!eventTitle.isBlank()) {
            return " tại sự kiện \"" + eventTitle + "\"";
        }
        if (!postId.isBlank()) {
            return " trên bài viết";
        }
        if (!eventId.isBlank()) {
            return " tại sự kiện";
        }
        return "";
    }

    private static Map<String, String> buildVariables(
            String occurredAt,
            String actorId,
            String actorName,
            String eventId,
            String eventTitle,
            String organizerId,
            String organizerName,
            String postId,
            String postSlug,
            String postTitle,
            String saleStartsAt,
            String reviewId,
            String replyId,
            String commentId,
            String parentCommentId,
            String reportId,
            String targetType,
            String targetId,
            String reason,
            String action,
            String note,
            String rating,
            String official,
            String authorType
    ) {
        Map<String, String> variables = new LinkedHashMap<>();
        putIfPresent(variables, "occurredAt", occurredAt);
        putIfPresent(variables, "actorId", actorId);
        putIfPresent(variables, "actorName", actorName);
        putIfPresent(variables, "eventId", eventId);
        putIfPresent(variables, "eventTitle", eventTitle);
        putIfPresent(variables, "organizerId", organizerId);
        putIfPresent(variables, "organizerName", organizerName);
        putIfPresent(variables, "postId", postId);
        putIfPresent(variables, "postSlug", postSlug);
        putIfPresent(variables, "postTitle", postTitle);
        putIfPresent(variables, "saleStartsAt", saleStartsAt);
        putIfPresent(variables, "reviewId", reviewId);
        putIfPresent(variables, "replyId", replyId);
        putIfPresent(variables, "commentId", commentId);
        putIfPresent(variables, "parentCommentId", parentCommentId);
        putIfPresent(variables, "reportId", reportId);
        putIfPresent(variables, "targetType", targetType);
        putIfPresent(variables, "targetId", targetId);
        putIfPresent(variables, "reason", reason);
        putIfPresent(variables, "action", action);
        putIfPresent(variables, "note", note);
        putIfPresent(variables, "rating", rating);
        putIfPresent(variables, "official", official);
        putIfPresent(variables, "authorType", authorType);
        return variables;
    }

    private static void putIfPresent(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? "" : child.asText("").trim();
    }
}
