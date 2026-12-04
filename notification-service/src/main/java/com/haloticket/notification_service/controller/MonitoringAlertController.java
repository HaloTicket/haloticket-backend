package com.haloticket.notification_service.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import com.haloticket.notification_service.service.MonitoringDeliveries;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class MonitoringAlertController {
    private static final String ADMIN = "/api/internal/monitoring/admin";
    private static final String SETTINGS = "monitoring_channel_settings";
    private static final String ALERTS = "monitoring_alerts";
    private static final String EVENTS = "monitoring_alert_events";
    private static final List<String> CHANNELS = List.of("email", "telegram", "zalo");
    private static final Set<String> SEVERITIES = Set.of("critical", "high", "medium", "warning", "info");
    private final MongoTemplate mongo;
    private final MonitoringDeliveries deliveries;

    public MonitoringAlertController(MongoTemplate mongo, MonitoringDeliveries deliveries) {
        this.mongo = mongo;
        this.deliveries = deliveries;
    }

    record ChannelInput(String id, boolean enabled, List<String> recipients) {}
    record ChannelSettings(List<ChannelInput> channels) {}
    record TestRequest(String channelId) {}
    record AlertEvent(String status, String fingerprint, String startsAt, String endsAt,
                      Map<String, String> labels, Map<String, String> annotations) {}
    record Webhook(List<AlertEvent> alerts) {}

    @GetMapping(ADMIN + "/alert-channels")
    public List<Document> channels() {
        return CHANNELS.stream().map(this::channel).toList();
    }

    private Document channel(String id) {
        Document settings = mongo.findById("channels", Document.class, SETTINGS);
        Document stored = settings == null ? null : settings.get(id, Document.class);
        var recipients = stored == null ? List.<String>of() : stored.getList("recipients", String.class);
        boolean enabled = stored != null && stored.getBoolean("enabled", false);
        String state = recipients.isEmpty() ? "NOT_CONFIGURED" : deliveries.readiness(id);
        return new Document("id", id).append("type", id.toUpperCase(java.util.Locale.ROOT))
                .append("label", switch (id) {
                    case "email" -> "Email";
                    case "telegram" -> "Telegram";
                    default -> "Zalo";
                }).append("enabled", enabled).append("recipients", recipients).append("status", state);
    }

    @PutMapping(ADMIN + "/alert-channels")
    public List<Document> configure(@RequestBody ChannelSettings request, @AuthenticationPrincipal Jwt admin) {
        if (request.channels() == null || request.channels().size() > CHANNELS.size()) {
            throw invalid("Invalid channel configuration");
        }
        Map<String, Document> settings = new LinkedHashMap<>();
        for (ChannelInput input : request.channels()) {
            if (input == null || input.id() == null || !CHANNELS.contains(input.id()) || settings.containsKey(input.id())
                    || input.recipients() == null || input.recipients().size() > 10) {
                throw invalid("Invalid channel configuration");
            }
            List<String> recipients = input.recipients().stream()
                    .map(value -> recipient(input.id(), value)).distinct().toList();
            settings.put(input.id(), new Document("enabled", input.enabled()).append("recipients", recipients));
        }
        Update update = new Update().set("updatedAt", new Date()).set("updatedBy", admin.getSubject());
        settings.forEach(update::set);
        mongo.upsert(Query.query(Criteria.where("_id").is("channels")), update, SETTINGS);
        mongo.insert(new Document("action", "MONITORING_CHANNELS_UPDATED").append("at", new Date())
                .append("actor", admin.getSubject()).append("channels", new ArrayList<>(settings.keySet())),
                "monitoring_admin_audit");
        return channels();
    }

    @PostMapping(ADMIN + "/alert-channels/test")
    public ResponseEntity<Document> sendTest(@RequestBody TestRequest request, @AuthenticationPrincipal Jwt admin) {
        String id = request.channelId();
        if (id == null || !CHANNELS.contains(id)) {
            throw invalid("Unknown channel");
        }
        Document channel = channel(id);
        if (!"CONFIGURED".equals(channel.getString("status"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Channel is not configured");
        }
        String batch = hash("test:" + id + ":" + Instant.now().getEpochSecond() / 60);
        for (String destination : channel.getList("recipients", String.class)) {
            deliveries.enqueue(batch, id, destination, "HaloTicket monitoring test notification", admin.getSubject());
        }
        return ResponseEntity.accepted().body(new Document("status", "QUEUED").append("id", batch));
    }

    @GetMapping(ADMIN + "/alert-deliveries")
    public List<Document> deliveryHistory() {
        return deliveries.list();
    }

    @GetMapping(ADMIN + "/alerts")
    public List<Document> active() {
        return mongo.find(Query.query(Criteria.where("status").is("FIRING"))
                .with(Sort.by(Sort.Direction.DESC, "updatedAt")).limit(100), Document.class, ALERTS);
    }

    @GetMapping(ADMIN + "/alerts/history")
    public List<Document> history() {
        return mongo.find(new Query().with(Sort.by(Sort.Direction.DESC, "updatedAt")).limit(100),
                Document.class, EVENTS);
    }

    @PostMapping(ADMIN + "/alerts/{alertId}/acknowledge")
    public Document acknowledge(@PathVariable String alertId, @AuthenticationPrincipal Jwt admin) {
        var selector = Query.query(Criteria.where("_id").is(alertId));
        var row = mongo.findAndModify(selector, new Update().set("acknowledgedAt", new Date())
                        .set("acknowledgedBy", admin.getSubject()),
                org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true),
                Document.class, ALERTS);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown alert");
        }
        return row;
    }

    @PostMapping("/api/internal/monitoring/grafana")
    public ResponseEntity<Void> webhook(@RequestBody Webhook request) {
        if (request.alerts() == null || request.alerts().size() > 100) {
            throw invalid("Invalid alert batch");
        }
        List<Document> channels = channels();
        for (AlertEvent event : request.alerts()) {
            if (event != null) {
                process(event, channels);
            }
        }
        return ResponseEntity.accepted().build();
    }

    private void process(AlertEvent event, List<Document> destinations) {
        if (!("firing".equals(event.status()) || "resolved".equals(event.status()))
                || event.fingerprint() == null || !event.fingerprint().matches("[0-9a-fA-F]{8,64}")) {
            throw invalid("Invalid Grafana alert");
        }
        boolean resolved = "resolved".equals(event.status());
        Instant starts = instant(event.startsAt());
        Instant transition = resolved ? instant(event.endsAt()) : starts;
        if (transition.isBefore(starts) || transition.isAfter(Instant.now().plusSeconds(300))) {
            throw invalid("Invalid alert transition time");
        }
        Map<String, String> labels = event.labels() == null ? Map.of() : event.labels();
        Map<String, String> annotations = event.annotations() == null ? Map.of() : event.annotations();
        String severity = labels.getOrDefault("severity", "warning");
        if (severity == null || !SEVERITIES.contains(severity)) {
            severity = "warning";
        }
        String name = clean(labels.getOrDefault("alertname", "HaloTicket"));
        String message = clean(annotations.getOrDefault("summary", name));
        String status = resolved ? "RESOLVED" : "FIRING";
        String key = hash(event.fingerprint() + ":" + starts);
        String eventId = hash(key + ":" + status);
        Document row = new Document("_id", eventId).append("id", key).append("name", name)
                .append("fingerprint", event.fingerprint())
                .append("serviceId", clean(labels.getOrDefault("service", ""))).append("message", message)
                .append("status", status).append("severity", severity)
                .append("startedAt", Date.from(starts)).append("updatedAt", Date.from(transition));
        try {
            mongo.insert(row, EVENTS);
        } catch (DuplicateKeyException duplicate) {
            // Khi sự kiện được gửi lại, bổ sung những mục chưa kịp ghi vào hàng đợi ở lần trước.
        }
        Update latest = new Update().setOnInsert("id", key);
        row.forEach((field, value) -> {
            if (!"_id".equals(field) && !"id".equals(field)) {
                latest.set(field, value);
            }
        });
        try {
            mongo.upsert(Query.query(Criteria.where("_id").is(key)
                    .orOperator(Criteria.where("updatedAt").lte(Date.from(transition)),
                                Criteria.where("updatedAt").exists(false))), latest, ALERTS);
        } catch (DuplicateKeyException lateUpdate) {
            return;
        }
        List<String> allowedChannels = Stream.of(labels.getOrDefault("delivery_channels", "").split(","))
                .filter(CHANNELS::contains).toList();
        int cooldown = cooldown(labels.get("cooldown_seconds"));
        for (Document channel : destinations) {
            String id = channel.getString("id");
            if (!channel.getBoolean("enabled", false) || !"CONFIGURED".equals(channel.getString("status"))
                    || (!allowedChannels.isEmpty() && !allowedChannels.contains(id))) {
                continue;
            }
            if (!resolved && !deliveries.allowFiring(event.fingerprint(), eventId, id, cooldown)) {
                continue;
            }
            for (String destination : channel.getList("recipients", String.class)) {
                deliveries.enqueue(eventId, id, destination, "[" + status + "] " + message, null);
            }
        }
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException | NullPointerException failure) {
            throw invalid("Invalid Grafana alert timestamp");
        }
    }

    private static int cooldown(String value) {
        try {
            return Math.max(0, Math.min(Integer.parseInt(value), 86_400));
        } catch (NumberFormatException missingOrInvalid) {
            return 0;
        }
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.substring(0, Math.min(value.length(), 512))
                .replaceAll("[\\p{Cntrl}]", " ")
                .replaceAll("(?i)(bearer\\s+|token=|password=|api[_-]?key=)\\S+", "$1[redacted]");
    }

    private static String recipient(String channel, String value) {
        if (value == null || value.isBlank() || value.length() > 254) {
            throw invalid("Invalid recipient");
        }
        String trimmed = value.strip();
        if ("email".equals(channel)) {
            try {
                var address = new InternetAddress(trimmed, true);
                address.validate();
                if (trimmed.equals(address.getAddress()) && trimmed.indexOf('@') > 0) {
                    return trimmed;
                }
            } catch (AddressException malformed) {
                throw invalid("Invalid email recipient");
            }
        } else if ("telegram".equals(channel) && trimmed.matches("-?[0-9]{4,20}|@[a-zA-Z0-9_]{5,32}")) {
            return trimmed;
        } else if ("zalo".equals(channel) && trimmed.matches("[0-9]{5,32}")) {
            return trimmed;
        }
        throw invalid("Invalid recipient");
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }
}
