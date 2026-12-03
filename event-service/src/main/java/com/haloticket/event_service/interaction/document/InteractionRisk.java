package com.haloticket.event_service.interaction.document;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.haloticket.event_service.interaction.exception.InteractionException;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.haloticket.event_service.shared.risk.RiskScanClient.JSON;

/** Kết quả quét hiện tại và trạng thái xử lý được lưu nguyên tử cùng nội dung tương tác. */
public record InteractionRisk(String id, String status, Integer score, String level, Boolean complete,
                              Instant assessedAt, String errorCode, String resultJson, String alertStatus,
                              Instant reviewedAt, String reviewedBy, Instant dueAt, String lease, int attempts) {
    public static InteractionRisk queued(boolean edited) {
        return new InteractionRisk(UUID.randomUUID().toString(), edited ? "STALE" : "QUEUED",
                null, null, null, null, null, null, null, null, null, Instant.now(), null, 0);
    }

    public InteractionRisk requeue() {
        return new InteractionRisk(id, "QUEUED", null, null, null, null, null, null, null,
                reviewedAt, reviewedBy, Instant.now(), null, 0);
    }

    public boolean pending() {
        return "QUEUED".equals(status) || "STALE".equals(status) || "RUNNING".equals(status);
    }

    public Map<String, Object> summary() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("status", status);
        if (score != null) result.put("risk_score", score);
        if (level != null) result.put("risk_level", level);
        if (complete != null) result.put("complete", complete);
        if (assessedAt != null) result.put("assessed_at", assessedAt);
        if (errorCode != null) result.put("errorCode", errorCode);
        if (alertStatus != null) result.put("alertStatus", alertStatus);
        if (reviewedAt != null) result.put("reviewedAt", reviewedAt);
        if (reviewedBy != null) result.put("reviewedBy", reviewedBy);
        return result;
    }

    public Map<String, Object> details() {
        Map<String, Object> result = new LinkedHashMap<>();
        if (resultJson != null) {
            try {
                result.putAll(JSON.readValue(resultJson, new TypeReference<Map<String, Object>>() {}));
            } catch (JsonProcessingException ignored) {
                // Vẫn đọc được điểm đã lưu nếu dữ liệu phân tích cũ sai định dạng.
            }
        }
        result.putAll(summary());
        return result;
    }

    public static boolean matches(InteractionRisk risk, String filter) {
        String validFilter = validatedFilter(filter);
        return switch (validFilter) {
            case "" -> true;
            case "UNSCORED" -> risk == null || risk.score() == null;
            case "INCOMPLETE" -> risk != null && risk.score() != null && Boolean.FALSE.equals(risk.complete());
            default -> risk != null && risk.score() != null && validFilter.equals(risk.level());
        };
    }

    public static void filter(List<Criteria> criteria, String rawRisk) {
        String filter = validatedFilter(rawRisk);
        switch (filter) {
            case "" -> { }
            case "UNSCORED" -> criteria.add(Criteria.where("risk.score").is(null));
            case "INCOMPLETE" -> {
                criteria.add(Criteria.where("risk.score").ne(null));
                criteria.add(Criteria.where("risk.complete").is(false));
            }
            default -> {
                criteria.add(Criteria.where("risk.score").ne(null));
                criteria.add(Criteria.where("risk.level").is(filter));
            }
        }
    }

    public static String validatedFilter(String rawFilter) {
        if (rawFilter == null) return "";
        String filter = rawFilter.strip().toUpperCase(Locale.ROOT);
        return switch (filter) {
            case "", "ALL" -> "";
            case "UNSCORED", "INCOMPLETE", "LOW", "MEDIUM", "HIGH" -> filter;
            default -> throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_RISK_FILTER");
        };
    }
}
