package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.NotificationServiceClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.Instant;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Hỗ trợ dựng nội dung và phát thông báo vòng đời sự kiện qua Kafka và notification-service. */
@Component
public class EventNotificationSupport {

    /** Các mục trong biểu mẫu từ chối mà admin có thể đánh dấu, kèm nhãn mà nhà tổ chức đọc trong thông báo. */
    private static final Map<String, String> FLAG_LABELS = Map.of(
            "posterImage", "Poster & Banner", "title", "Tên & Mô tả", "dates", "Thời gian",
            "tickets", "Hạng vé", "location", "Địa điểm", "paymentInfo", "Thanh toán");

    private final StaffAssignmentRepository staffAssignmentRepository;
    private final ObjectMapper objectMapper;
    private final NotificationServiceClient notificationServiceClient;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final BlogNotificationOutboxRepository outbox;

    @Autowired
    EventNotificationSupport(
            StaffAssignmentRepository staffAssignmentRepository,
            ObjectMapper objectMapper,
            ObjectProvider<NotificationServiceClient> notificationClientProvider,
            ObjectProvider<KafkaTemplate<String, Object>> kafkaTemplateProvider,
            BlogNotificationOutboxRepository outbox) {
        this(staffAssignmentRepository, objectMapper,
                notificationClientProvider != null ? notificationClientProvider.getIfAvailable() : null,
                kafkaTemplateProvider != null ? kafkaTemplateProvider.getIfAvailable() : null, outbox);
    }

    EventNotificationSupport(
            StaffAssignmentRepository staffAssignmentRepository,
            ObjectMapper objectMapper,
            NotificationServiceClient notificationServiceClient,
            KafkaTemplate<String, Object> kafkaTemplate) {
        this(staffAssignmentRepository, objectMapper, notificationServiceClient, kafkaTemplate, null);
    }

    private EventNotificationSupport(StaffAssignmentRepository staffAssignmentRepository, ObjectMapper objectMapper,
            NotificationServiceClient notificationServiceClient, KafkaTemplate<String, Object> kafkaTemplate,
            BlogNotificationOutboxRepository outbox) {
        this.staffAssignmentRepository = staffAssignmentRepository;
        this.objectMapper = objectMapper;
        this.notificationServiceClient = notificationServiceClient;
        this.kafkaTemplate = kafkaTemplate;
        this.outbox = outbox;
    }

    /** Người được báo về kết quả duyệt: OWNER đang hoạt động trong phân công của sự kiện; không có thì dùng giá trị mặc định {@code user_default_id}. */
    String recipientOf(Event event) {
        if (event.getCreatedBy() != null && !event.getCreatedBy().isBlank()) return event.getCreatedBy();
        return staffAssignmentRepository.findByEventId(event.getId()).stream()
                .filter(a -> a.getRole() == StaffRole.OWNER
                        && a.getStatus() == StaffAssignmentStatus.ACTIVE && a.getUserId() != null)
                .map(StaffAssignment::getUserId).findFirst().orElse("user_default_id");
    }

    /** Gửi thông báo kết quả duyệt (lần đầu hoặc duyệt bản cập nhật) tới chủ sự kiện. */
    void notifyApprovalDecision(Event event, String recipientUserId, EventApprovalStatus prevStatus, boolean registration) {
        Map<String, Object> approvalVariables = eventNotificationVariables(event, List.of());
        if (registration) approvalVariables.put("organizerRegistration", true);
        if (prevStatus == EventApprovalStatus.UPDATE_PENDING) {
            publish(recipientUserId, "EVENT_UPDATE_APPROVED", "Sự kiện đã được phê duyệt cập nhật!",
                    "Các thay đổi cập nhật cho sự kiện \"" + event.getTitle() + "\" đã được phê duyệt.", approvalVariables);
        } else {
            publish(recipientUserId, "EVENT_APPROVED", "Sự kiện đã được phê duyệt!",
                    "Sự kiện \"" + event.getTitle() + "\" của bạn đã được phê duyệt chính thức.", approvalVariables);
        }
    }

    /** Gửi thông báo từ chối sự kiện kèm lý do, các mục cần sửa và đường dẫn tới trang chỉnh sửa. */
    void notifyRejection(Event event, String recipientUserId, String reason, String notes,
                         boolean requestChanges, boolean eventUpdate) {
        List<String> flagged = flaggedFieldsOf(notes);
        String where = flagged.isEmpty() ? "" : " Mục cần sửa: "
                + flagged.stream().map(FLAG_LABELS::get).collect(Collectors.joining(", ")) + ".";
        if (requestChanges) {
            var variables = eventNotificationVariables(event, flagged);
            if (eventUpdate) variables.put("eventUpdate", true);
            else variables.put("link", "/organizer/create-event?id=" + event.getId());
            publish(recipientUserId, "EVENT_CHANGES_REQUESTED", "Hồ sơ sự kiện cần chỉnh sửa",
                    "Hồ sơ sự kiện \"" + event.getTitle() + "\" cần chỉnh sửa. " + shorten(reason, 500) + where,
                    variables);
            return;
        }
        publish(recipientUserId, "EVENT_REJECTED", "Sự kiện đã bị từ chối, xem lý do.",
                "Sự kiện \"" + event.getTitle() + "\" của bạn bị từ chối phê duyệt. Lý do: "
                        + shorten(reason != null && !reason.isBlank() ? reason : "Cần chỉnh sửa lại thông tin.", 500) + "."
                        + where + " Nhấn vào để xem chi tiết và chỉnh sửa.",
                eventNotificationVariables(event, flagged));
    }

    /** Gửi thông báo không kèm dữ liệu bổ sung. */
    void publish(String userId, String type, String title, String message) {
        publish(userId, type, title, message, null);
    }

    /**
     * Gửi thông báo cho người dùng (hoặc nhóm như {@code ADMIN}) qua Kafka (topic {@code haloticket.direct.notification.v1}) và qua notification-service nếu có. Lỗi gửi bị bỏ qua để không ảnh hưởng nghiệp vụ chính.
     * @param userId người nhận, rỗng thì không gửi
     * @param type loại thông báo
     * @param title tiêu đề
     * @param message nội dung
     * @param variables dữ liệu kèm theo (dạng JSON), có thể null
     */
    public void publish(String userId, String type, String title, String message, Map<String, Object> variables) {
        if (userId == null || userId.isBlank()) return;

        Map<String, String> payload = new HashMap<>();
        payload.put("userId", userId);
        payload.put("recipientUserId", userId);
        payload.put("type", type);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("timestamp", LocalDateTime.now().toString());
        if (variables != null && !variables.isEmpty()) {
            try {
                payload.put("variables", objectMapper.writeValueAsString(variables));
            } catch (Exception e) {
                // thông báo vẫn được gửi, chỉ thiếu dữ liệu kèm theo
            }
        }

        if (outbox != null && TransactionSynchronizationManager.isActualTransactionActive()) {
            enqueue(userId, type, "DIRECT", payload);
            return;
        }

        if (kafkaTemplate != null) {
            try {
                kafkaTemplate.send("haloticket.direct.notification.v1", userId, payload);
            } catch (Exception e) {
                // bỏ qua lỗi, thông báo không được làm hỏng nghiệp vụ chính
            }
        }

        if (notificationServiceClient != null) {
            try {
                notificationServiceClient.publishNotification(new HashMap<>(payload));
            } catch (Exception e) {
                // bỏ qua lỗi, thông báo không được làm hỏng nghiệp vụ chính
            }
        }
    }

    public void enqueueOrganizerRoleGrant(String userId) {
        if (outbox != null) enqueue(userId, "ORGANIZER_ROLE_GRANT", "ORGANIZER_ROLE", Map.of());
    }

    private void enqueue(String userId, String type, String channel, Map<String, String> payload) {
        try {
            Instant now = Instant.now();
            outbox.save(BlogNotificationOutbox.builder().eventKey(UUID.randomUUID().toString())
                    .postId(userId).eventType(type).deliveryChannel(channel).payload(objectMapper.writeValueAsString(payload))
                    .status(BlogNotificationOutbox.STATUS_PENDING).createdAt(now).nextAttemptAt(now).build());
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize event notification", failure);
        }
    }

    /** Các admin đã đánh dấu (ghi chú từ chối là JSON gồm flaggedFields, noteText, flaggedQuotes); tên không biết sẽ bị bỏ. */
    private List<String> flaggedFieldsOf(String notes) {
        if (notes == null || notes.isBlank()) return List.of();
        try {
            JsonNode root = objectMapper.readTree(notes);
            List<String> out = new ArrayList<>();
            for (JsonNode field : root.path("flaggedFields")) {
                String name = field.asText("");
                if (FLAG_LABELS.containsKey(name) && !out.contains(name)) out.add(name);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Dữ liệu để web mở đúng sự kiện từ thông báo: id sự kiện, đường dẫn cần tới và các mục cần sửa. */
    private static Map<String, Object> eventNotificationVariables(Event event, List<String> flaggedFields) {
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("eventId", event.getId());
        if (Boolean.TRUE.equals(event.getRegisterNewOrganizer())) variables.put("organizerRegistration", true);
        variables.put("link", "/organizer/events/" + event.getId() + "/manage/edit");
        if (!flaggedFields.isEmpty()) variables.put("flaggedFields", flaggedFields);
        return variables;
    }

    /** Rút gọn văn bản còn tối đa {@code max} ký tự, thêm dấu ba chấm khi bị cắt. */
    private static String shorten(String text, int max) {
        String value = text == null ? "" : text.strip();
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }
}

