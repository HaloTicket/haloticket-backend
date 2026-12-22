package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;

import static com.haloticket.notification_service.authz.NotificationScopeGuard.SHARED_ADMIN;

@Component
@RequiredArgsConstructor
public class PayoutNotificationListener {
    private static final String TOPIC = "haloticket.payout.lifecycle.v1";
    private static final String RECEIPTS = "payout_email_receipts";
    private final ObjectMapper mapper;
    private final NotificationService notifications;
    private final RecipientDirectory directory;
    private final NotificationEmailSender mail;
    private final MongoTemplate mongo;

    record Change(String changeId, String payoutId, String organizerId, long amount, String status) {
        String title() {
            return switch (status) {
                case "REQUESTED" -> "Đã tiếp nhận yêu cầu rút tiền";
                case "APPROVED" -> "Đã duyệt yêu cầu rút tiền, đang chờ chuyển";
                case "PROCESSING" -> "Đang chuyển tiền cho Ban tổ chức";
                case "COMPLETED" -> "Đã chi trả cho Ban tổ chức";
                case "REJECTED" -> "Yêu cầu rút tiền bị từ chối";
                case "DISPUTE" -> "Yêu cầu rút tiền đang tạm giữ để kiểm tra";
                case "PENDING" -> "Yêu cầu rút tiền đã được mở lại";
                case "CANCELLED" -> "Đã hủy yêu cầu rút tiền";
                default -> throw new IllegalArgumentException("Invalid payout status");
            };
        }

        String message() {
            String value = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN")).format(amount);
            return "Yêu cầu " + payoutId + " với số tiền " + value + " ₫. "
                    + switch (status) {
                        case "DISPUTE", "REJECTED" -> "Mở chi tiết yêu cầu để xem lý do.";
                        case "REQUESTED", "PENDING" -> "Yêu cầu đang chờ xét duyệt.";
                        default -> title() + ".";
                    };
        }
    }

    private Change parse(String payload) throws IOException {
        Change change = mapper.readValue(payload, Change.class);
        if (change.changeId() == null || change.changeId().isBlank() || change.payoutId() == null
                || !change.payoutId().matches("[A-Za-z0-9_-]{1,100}") || change.organizerId() == null
                || change.organizerId().isBlank() || SHARED_ADMIN.equalsIgnoreCase(change.organizerId())
                || change.amount() <= 0) throw new IllegalArgumentException("Invalid payout notification");
        return change;
    }

    @KafkaListener(topics = TOPIC, groupId = "notification-payout-inbox")
    public void inbox(String payload) throws IOException {
        Change change = parse(payload);
        String key = "payout:" + change.changeId();
        String type = "PAYOUT_" + change.status();
        String variables = mapper.createObjectNode().put("payoutId", change.payoutId()).toString();
        if ("REQUESTED".equals(change.status()) || "CANCELLED".equals(change.status())) {
            String title = "REQUESTED".equals(change.status()) ? "Có yêu cầu rút tiền mới" : "BTC đã hủy yêu cầu rút tiền";
            notifications.publishDirectEvent(key + ":admin", SHARED_ADMIN, type, title, change.message(), variables);
        }
        notifications.publishDirectEvent(key + ":owner", change.organizerId(), type, change.title(), change.message(), variables);
    }

    // Separate offsets keep SMTP retries independent of the in-app inbox and WebSocket.
    @KafkaListener(topics = TOPIC, groupId = "notification-payout-email")
    public void email(String payload) throws IOException {
        Change change = parse(payload);
        if (mongo.exists(Query.query(Criteria.where("_id").is(change.changeId())), RECEIPTS)) return;
        String id = directory.canonicalIdOrAlias(change.organizerId());
        var contact = directory.recipientContacts(List.of(id)).get(id);
        if (contact == null) throw new IllegalStateException("Payout recipient is unavailable");
        mail.sendPayoutConfirmation(contact.email(), contact.fullName(), change.title(), change.message(), change.payoutId());
        mongo.insert(new Document("_id", change.changeId()).append("sentAt", new java.util.Date()), RECEIPTS);
    }
}
