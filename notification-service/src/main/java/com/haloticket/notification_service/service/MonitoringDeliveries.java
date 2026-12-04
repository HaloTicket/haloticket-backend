package com.haloticket.notification_service.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;

/** Gửi cảnh báo từ hàng đợi lưu trong cơ sở dữ liệu thông báo và dùng bộ gửi email hiện có. */
@Service
public class MonitoringDeliveries {
    static final String COLLECTION = "monitoring_deliveries";

    private final MongoTemplate mongo;
    private final JavaMailSender mail;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final String from;
    private final boolean smtpReady;
    private final String telegramToken;

    public MonitoringDeliveries(MongoTemplate mongo, JavaMailSender mail, ObjectMapper json,
            @Value("${notification.mail.from}") String from,
            @Value("${spring.mail.username:}") String username,
            @Value("${spring.mail.password:}") String password,
            @Value("${SMTP_AUTH:true}") boolean smtpAuth,
            @Value("${ALERT_TELEGRAM_BOT_TOKEN:}") String telegramToken) {
        this.mongo = mongo;
        this.mail = mail;
        this.json = json;
        this.from = from;
        this.smtpReady = !smtpAuth || (!username.isBlank() && !password.isBlank());
        this.telegramToken = telegramToken;
    }

    public String readiness(String channel) {
        return switch (channel) {
            case "email" -> smtpReady ? "CONFIGURED" : "NOT_CONFIGURED";
            case "telegram" -> telegramToken.matches("[0-9]{4,}:[A-Za-z0-9_-]{15,}")
                    ? "CONFIGURED" : "NOT_CONFIGURED";
            default -> "NOT_CONFIGURED";
        };
    }

    public List<Document> list() {
        var query = new Query().with(Sort.by(Sort.Direction.DESC, "createdAt")).limit(100);
        query.fields().exclude("recipient").exclude("nextAt").exclude("leaseUntil");
        return mongo.find(query, Document.class, COLLECTION);
    }

    public void enqueue(String batch, String channel, String recipient, String message, String operator) {
        String id;
        try {
            id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((batch + ":" + channel + ":" + recipient).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        Date current = new Date();
        Document delivery = new Document("_id", id).append("id", id)
                .append("channelId", channel).append("channelType", channel.toUpperCase(java.util.Locale.ROOT))
                .append("recipient", recipient).append("message", message).append("status", "QUEUED")
                .append("createdAt", current).append("updatedAt", current).append("nextAt", current)
                .append("operator", operator);
        try {
            mongo.insert(delivery, COLLECTION);
        } catch (DuplicateKeyException duplicate) {
            // Tổ hợp sự kiện, kênh và người nhận này đã có trong hàng đợi.
        }
    }

    public boolean allowFiring(String fingerprint, String batch, String channel, int cooldownSeconds) {
        if (cooldownSeconds <= 0) {
            return true;
        }
        String id = fingerprint + ":" + channel;
        Date current = new Date();
        Query scope = Query.query(Criteria.where("_id").is(id)
                .orOperator(Criteria.where("until").lte(current), Criteria.where("lastBatch").is(batch),
                        Criteria.where("until").exists(false)));
        try {
            mongo.upsert(scope, new Update().set("lastBatch", batch)
                    .set("until", Date.from(current.toInstant().plusSeconds(cooldownSeconds))),
                    "monitoring_delivery_cooldowns");
            return true;
        } catch (DuplicateKeyException held) {
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${MONITORING_DELIVERY_POLL_MS:5000}")
    public void submitPending() {
        Date current = new Date();
        // Nhà cung cấp có thể đã tiếp nhận lần gửi bị gián đoạn. Giữ trạng thái chưa xác định.
        mongo.updateMulti(Query.query(Criteria.where("status").is("PROCESSING").and("leaseUntil").lte(current)),
                new Update().set("status", "UNCERTAIN").set("updatedAt", current), COLLECTION);
        Query next = Query.query(Criteria.where("status").is("QUEUED").and("nextAt").lte(current))
                .with(Sort.by("nextAt"));
        Document delivery = mongo.findAndModify(next,
                new Update().set("status", "PROCESSING").set("updatedAt", current)
                        .set("leaseUntil", Date.from(Instant.now().plusSeconds(90))).inc("attempts", 1),
                FindAndModifyOptions.options().returnNew(true), Document.class, COLLECTION);
        if (delivery == null) {
            return;
        }
        String channel = delivery.getString("channelId");
        String status = "FAILED";
        boolean retry = false;
        try {
            if (channel.equals("email")) {
                SimpleMailMessage message = new SimpleMailMessage();
                message.setFrom(from);
                message.setTo(delivery.getString("recipient"));
                message.setSubject("HaloTicket monitoring");
                message.setText(delivery.getString("message"));
                mail.send(message);
                status = "ACCEPTED";
            } else if (channel.equals("telegram")) {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create("https://api.telegram.org/bot" + telegramToken + "/sendMessage"))
                        .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                                "chat_id", delivery.getString("recipient"), "text", delivery.getString("message")))))
                        .build();
                var provider = http.send(request, HttpResponse.BodyHandlers.discarding());
                status = provider.statusCode() == 200 ? "ACCEPTED" : "FAILED";
                retry = provider.statusCode() == 429;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status = "UNCERTAIN";
        } catch (Exception failure) {
            // SMTP hoặc HTTP có thể hết thời gian chờ sau khi nhà cung cấp đã tiếp nhận yêu cầu.
            status = "UNCERTAIN";
        }
        Update outcome = new Update().set("status", status).set("updatedAt", new Date()).unset("leaseUntil");
        if (retry && delivery.getInteger("attempts", 0) < 3) {
            outcome.set("status", "QUEUED").set("nextAt", Date.from(Instant.now().plusSeconds(60)));
        }
        mongo.updateFirst(Query.query(Criteria.where("_id").is(delivery.getString("_id"))
                .and("status").is("PROCESSING")), outcome, COLLECTION);
    }
}
