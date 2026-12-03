package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.document.RiskSubject;
import com.haloticket.event_service.interaction.dto.InteractionDtos.PageResult;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.risk.RiskScanClient.ScanFailure;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class InteractionRiskService {
    private static final List<String> ACTIVE_SCAN = List.of("QUEUED", "STALE", "RUNNING");
    private static final Set<String> LEVELS = Set.of("LOW", "MEDIUM", "HIGH");
    private static final Set<String> ALERT_KINDS = Set.of("REVIEW", "REVIEW_REPLY", "COMMENT", "EVENT_REVIEW",
            "BLOG_COMMENT", "EVENT_QUESTION", "EVENT_ANSWER", "ORGANIZER_REPLY");
    private static final int MAX_ATTEMPTS = 3;
    private final MongoTemplate mongo;
    private final EventAccessService access;
    private final InteractionHelper helper;

    public Map<String, Object> rescan(ReportTargetType type, String id) {
        access.requirePlatformAdmin();
        Class<? extends RiskSubject> model = model(type);
        for (int attempt = 0; attempt < 3; attempt++) {
            RiskSubject source = mongo.findOne(Query.query(live(id)), model);
            if (source == null) throw new InteractionException(HttpStatus.NOT_FOUND, "INVALID_INTERACTION_TARGET");
            InteractionRisk current = source.getRisk();
            if (current != null && current.pending()) return current.details();

            Criteria expected = live(id);
            InteractionRisk queued;
            if (current == null) {
                expected.and("risk").is(null);
                queued = InteractionRisk.queued(false);
            } else {
                expected.and("risk.id").is(current.id()).and("risk.status").is(current.status())
                        .and("risk.reviewedAt").is(current.reviewedAt());
                queued = current.requeue();
            }
            if (mongo.updateFirst(Query.query(expected), Update.update("risk", queued), model).getMatchedCount() > 0) {
                return queued.details();
            }
        }
        throw new InteractionException(HttpStatus.CONFLICT, "INTERACTION_RISK_CHANGED");
    }

    public void queueIfMissing(ReportTargetType type, String id) {
        mongo.updateFirst(Query.query(live(id).and("risk").is(null)),
                Update.update("risk", InteractionRisk.queued(false)), model(type));
    }

    public Map<String, Object> review(ReportTargetType type, String id, String assessmentId, String actorId) {
        access.requirePlatformAdmin();
        Class<? extends RiskSubject> model = model(type);
        Criteria target = live(id).and("risk.id").is(assessmentId).and("risk.status").is("COMPLETE");
        RiskSubject updated = mongo.findAndModify(Query.query(target.and("risk.alertStatus").is("PENDING")),
                Update.update("risk.alertStatus", "REVIEWED").set("risk.reviewedAt", Instant.now())
                        .set("risk.reviewedBy", actorId),
                FindAndModifyOptions.options().returnNew(true), model);
        if (updated != null) return updated.getRisk().details();

        var source = mongo.findOne(Query.query(live(id).and("risk.id").is(assessmentId)
                .and("risk.alertStatus").is("REVIEWED")), model);
        if (source != null) return source.getRisk().details();
        throw new InteractionException(HttpStatus.CONFLICT, "INTERACTION_RISK_CHANGED");
    }

    record Claim(ReportTargetType type, String targetId, String content, boolean hasMedia, InteractionRisk risk) {}

    Claim claim(ReportTargetType type, long leaseSeconds) {
        Instant now = Instant.now();
        var due = Query.query(Criteria.where("risk.status").in(ACTIVE_SCAN).and("risk.dueAt").lte(now)
                .and("status").ne("DELETED")).with(Sort.by("risk.dueAt", "_id"));
        var claim = new Update().set("risk.status", "RUNNING").set("risk.lease", UUID.randomUUID().toString())
                .set("risk.dueAt", now.plusSeconds(leaseSeconds)).inc("risk.attempts", 1).unset("risk.errorCode");
        RiskSubject source = mongo.findAndModify(due, claim, FindAndModifyOptions.options().returnNew(true), model(type));
        if (source == null) return null;
        boolean hasMedia = source instanceof ReviewDocument review && review.getMedia() != null && !review.getMedia().isEmpty();
        return new Claim(type, source.getId(), source.getContent(), hasMedia, source.getRisk());
    }

    boolean hasAttempts(Claim claim) {
        return claim.risk().attempts() <= MAX_ATTEMPTS;
    }

    void complete(Claim claim, JsonNode response) {
        if (response == null || !response.isObject() || !response.has("risk_score") || !response.has("risk_level")
                || !response.path("complete").isBoolean() || !response.path("coverage").isObject()
                || !response.path("reason_items").isArray() || !response.path("reasons").isArray()) {
            throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
        }
        JsonNode value = response.get("risk_score");
        String level = response.get("risk_level").textValue();
        Integer score = null;
        if (!value.isNull()) {
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0 || value.intValue() > 100
                    || level == null || !LEVELS.contains(level)) {
                throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
            }
            score = value.intValue();
        } else if (!response.get("risk_level").isNull() || response.path("complete").booleanValue()) {
            throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
        }

        // Mỗi phiên bản nội dung có rủi ro Trung bình hoặc Cao tạo một cảnh báo để Admin xem xét.
        var previous = claim.risk();
        String alert = "MEDIUM".equals(level) || "HIGH".equals(level)
                ? previous.reviewedAt() == null ? "PENDING" : "REVIEWED" : null;
        var done = new InteractionRisk(previous.id(), "COMPLETE", score, level, response.path("complete").booleanValue(),
                Instant.now(), null, response.toString(), alert, previous.reviewedAt(), previous.reviewedBy(),
                null, null, previous.attempts());
        writeOwned(claim, done);
    }

    void fail(Claim claim, String code, boolean transientFailure) {
        var previous = claim.risk();
        boolean retry = transientFailure && previous.attempts() < MAX_ATTEMPTS;
        var next = new InteractionRisk(previous.id(), retry ? "QUEUED" : "FAILED", null, null, null, null,
                code, null, null, previous.reviewedAt(), previous.reviewedBy(),
                retry ? Instant.now().plusSeconds(5L << previous.attempts()) : null, null, previous.attempts());
        writeOwned(claim, next);
    }

    private void writeOwned(Claim claim, InteractionRisk result) {
        mongo.updateFirst(Query.query(live(claim.targetId()).and("risk.id").is(claim.risk().id())
                        .and("risk.lease").is(claim.risk().lease()).and("risk.status").is("RUNNING")),
                Update.update("risk", result), model(claim.type()));
    }

    public record RiskAlert(String targetType, String targetId, String content, String authorName, String contentKind,
                            Map<String, Object> risk) {}

    public PageResult<RiskAlert> alerts(String targetType, String risk, String reviewStatus, String sortBy,
                                      String sortDirection, int page, int pageSize) {
        access.requirePlatformAdmin();
        int size = InteractionHelper.clampPageSize(pageSize);
        int safePage = InteractionHelper.clampPage(page);
        List<Criteria> predicates = new ArrayList<>();
        if (reviewStatus == null || reviewStatus.isBlank() || "ALL".equals(reviewStatus)) {
            predicates.add(Criteria.where("risk.alertStatus").in("PENDING", "REVIEWED"));
        } else if ("PENDING".equals(reviewStatus) || "REVIEWED".equals(reviewStatus)) {
            predicates.add(Criteria.where("risk.alertStatus").is(reviewStatus));
        } else {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_ALERT_STATUS");
        }
        InteractionRisk.filter(predicates, risk);
        predicates.add(Criteria.where("status").ne("DELETED"));
        Document match = new Document("$match", new Criteria().andOperator(predicates.toArray(Criteria[]::new)).getCriteriaObject());
        List<Document> pipeline = new ArrayList<>(alertSource(ReportTargetType.REVIEW, match));
        for (ReportTargetType type : List.of(ReportTargetType.COMMENT, ReportTargetType.REVIEW_REPLY)) {
            pipeline.add(new Document("$unionWith", new Document("coll", mongo.getCollectionName(model(type)))
                    .append("pipeline", alertSource(type, match))));
        }
        if (targetType != null && !targetType.isBlank() && !"ALL".equals(targetType)) {
            if (!ALERT_KINDS.contains(targetType)) throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_INTERACTION_TARGET");
            pipeline.add(new Document("$match", new Document("$or", List.of(new Document("contentKind", targetType),
                    new Document("targetType", targetType)))));
        }

        String field = "riskScore".equals(sortBy) ? "risk.score" : "risk.assessedAt";
        int direction = "ASC".equalsIgnoreCase(sortDirection) ? 1 : -1;
        pipeline.add(new Document("$facet", new Document("rows", List.of(
                new Document("$sort", new Document(field, direction).append("targetType", 1).append("_id", 1)),
                new Document("$skip", (long) safePage * size),
                new Document("$limit", size))).append("total", List.of(new Document("$count", "value")))));
        Document result = mongo.getCollection(mongo.getCollectionName(ReviewDocument.class)).aggregate(pipeline).first();
        if (result == null) return InteractionHelper.pageResult(List.of(), safePage, size, 0);
        var rows = result.getList("rows", Document.class);
        var total = result.getList("total", Document.class);
        long count = total.isEmpty() ? 0 : total.getFirst().get("value", Number.class).longValue();
        var users = helper.usersById(rows.stream().map(row -> row.getString("authorId")).filter(Objects::nonNull).collect(Collectors.toSet()));
        var organizers = helper.organizersById(rows.stream().filter(InteractionRiskService::organizerReply)
                .map(row -> row.getString("organizerId")).filter(Objects::nonNull).collect(Collectors.toSet()));
        var items = rows.stream().map(row -> {
            var assessment = mongo.getConverter().read(InteractionRisk.class, row.get("risk", Document.class));
            String authorId = row.getString("authorId");
            String organizerId = row.getString("organizerId");
            var organizer = organizerId == null || !organizerReply(row) ? null : organizers.get(organizerId);
            String authorName = organizer == null ? InteractionHelper.displayUserName(
                    authorId == null ? null : users.get(authorId), "Người dùng") : InteractionHelper.displayOrganizerName(organizer);
            return new RiskAlert(row.getString("targetType"), row.get("_id").toString(), row.getString("content"),
                    authorName, row.getString("contentKind"), assessment.details());
        }).toList();
        return InteractionHelper.pageResult(items, safePage, size, count);
    }

    private static List<Document> alertSource(ReportTargetType type, Document match) {
        Object kind = switch (type) {
            case REVIEW -> literal("EVENT_REVIEW");
            case REVIEW_REPLY -> literal("ORGANIZER_REPLY");
            case COMMENT -> new Document("$switch", new Document("branches", List.of(
                    new Document("case", new Document("$eq", List.of("$targetType", "BLOG_POST"))).append("then", "BLOG_COMMENT"),
                    new Document("case", new Document("$ne", List.of(new Document("$ifNull", List.of("$parentId", "")), "")))
                            .append("then", "EVENT_ANSWER"))).append("default", "EVENT_QUESTION"));
        };
        return List.of(match, new Document("$project", new Document("content", 1).append("risk", 1)
                .append("authorId", type == ReportTargetType.REVIEW ? "$userId" : "$authorId")
                .append("organizerId", 1).append("authorType", 1)
                .append("targetType", literal(type.name())).append("contentKind", kind)));
    }

    private static boolean organizerReply(Document row) {
        return "REVIEW_REPLY".equals(row.getString("targetType")) || "ORGANIZER".equals(row.getString("authorType"));
    }

    private static Document literal(String value) {
        return new Document("$literal", value);
    }

    private static Criteria live(String id) {
        return Criteria.where("_id").is(id).and("status").ne("DELETED");
    }

    private static Class<? extends RiskSubject> model(ReportTargetType type) {
        return switch (type) {
            case REVIEW -> ReviewDocument.class;
            case COMMENT -> CommentDocument.class;
            case REVIEW_REPLY -> ReviewReplyDocument.class;
        };
    }
}
