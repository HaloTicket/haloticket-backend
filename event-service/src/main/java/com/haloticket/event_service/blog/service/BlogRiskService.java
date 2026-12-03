package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.haloticket.event_service.blog.dto.BlogDtos.RiskSummary;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.ModerationLog;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionRisk;
import com.haloticket.event_service.blog.entity.BlogRiskAttempt;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import com.haloticket.event_service.blog.model.BlogModel.Action;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.blog.service.BlogAssembler.Loaded;
import com.haloticket.event_service.blog.service.BlogRiskScanClient.ScanFailure;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.haloticket.event_service.blog.service.BlogRiskScanClient.JSON;

@Service
@RequiredArgsConstructor
public class BlogRiskService {
    private static final int MAX_ATTEMPTS = 3;
    private static final String SCANNER_ACTOR = "system:sesiscan";

    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final BlogRiskRepository risks;
    private final BlogRiskAttemptRepository attempts;
    private final BlogModerationLogRepository logs;
    private final BlogTagRepository tags;
    private final EventRepository events;
    private final BlogAssembler assembler;
    private final ApplicationEventPublisher publisher;

    record Claim(String postId, String revisionId, int attemptNumber, String input) {}

    record Result(RiskLevel level, int score, boolean complete, String rulesetVersion, String json) {
        static Result parse(JsonNode value) {
            if (value == null || !value.isObject()
                    || !value.path("risk_level").isTextual()
                    || !value.path("risk_score").isIntegralNumber()
                    || !value.path("risk_score").canConvertToInt()
                    || !value.path("complete").isBoolean()
                    || !value.path("coverage").isObject()
                    || !value.path("reason_items").isArray() || !value.path("reasons").isArray()) {
                throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
            }
            RiskLevel level;
            try {
                level = RiskLevel.valueOf(value.path("risk_level").asText());
            } catch (IllegalArgumentException ex) {
                throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
            }
            int score = value.path("risk_score").intValue();
            String version = value.path("ruleset_version").textValue();
            if (score < 0 || score > 100 || (version != null && version.length() > 100)) {
                throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
            }
            return new Result(level, score, value.path("complete").booleanValue(), version, value.toString());
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void queueOnSubmit(BlogPost post, Loaded loaded, BlogActor actor) {
        queue(post, loaded, actor.userId(), Action.RISK_QUEUED);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(String revisionId) {
        BlogRevision revision = revisions.findById(revisionId).orElseThrow(BlogRiskService::notFound);
        BlogPost post = posts.findById(revision.getPostId()).orElseThrow(BlogRiskService::notFound);
        requireSubmitted(post, revision);
        return detailPayload(revisionId, risks.findById(revisionId).orElse(null));
    }

    @Transactional
    public Map<String, Object> recheck(String revisionId, BlogActor actor) {
        String postId = revisions.findPostIdById(revisionId).orElseThrow(BlogRiskService::notFound);
        BlogPost post = posts.findByIdForUpdate(postId).orElseThrow(BlogRiskService::notFound);
        Loaded loaded = assembler.loadOne(revisionId);
        requireSubmitted(post, loaded.revision());
        return detailPayload(revisionId, queue(post, loaded, actor.userId(), Action.RISK_RECHECKED));
    }

    private BlogRevisionRisk queue(BlogPost post, Loaded loaded, String actorId, Action action) {
        String revisionId = loaded.revision().getId();
        BlogRevisionRisk risk = risks.findById(revisionId).orElse(null);
        RiskStatus previous = risk == null ? RiskStatus.UNSCORED : risk.getStatus();
        if (previous == RiskStatus.QUEUED || previous == RiskStatus.RUNNING) return risk;
        if (risk == null) {
            risk = new BlogRevisionRisk();
            risk.setRevisionId(revisionId);
            risk.setPostId(post.getId());
        }
        risk.setScanInput(snapshot(post.getId(), loaded));
        risk.setRequestedBy(actorId);
        risk.setAttemptsInRun(0);
        risk.setStatus(RiskStatus.QUEUED);
        risk.setDueAt(Instant.now());
        risk.setErrorCode(null);
        risk = risks.save(risk);
        audit(risk, action, previous, actorId, null, null, null);
        return risk;
    }

    @Transactional
    public Claim claim(String postId, String revisionId, long leaseSeconds) {
        BlogPost post = posts.findByIdForUpdate(postId).orElse(null);
        if (post == null || post.getDeletedAt() != null) return null;
        BlogRevisionRisk risk = risks.findById(revisionId).orElse(null);
        Instant now = Instant.now();
        if (risk == null || !postId.equals(risk.getPostId()) || risk.getDueAt() == null || risk.getDueAt().isAfter(now)) return null;
        if (risk.getStatus() == RiskStatus.RUNNING) {
            recordFailure(risk, "SCAN_LEASE_EXPIRED", true, now);
            return null;
        }
        if (risk.getStatus() != RiskStatus.QUEUED) return null;

        risk.setStatus(RiskStatus.RUNNING);
        risk.setAttemptNumber(risk.getAttemptNumber() + 1);
        risk.setAttemptsInRun(risk.getAttemptsInRun() + 1);
        risk.setDueAt(now.plusSeconds(leaseSeconds));
        risk.setErrorCode(null);
        BlogRiskAttempt attempt = new BlogRiskAttempt();
        attempt.setRevisionId(revisionId);
        attempt.setAttemptNumber(risk.getAttemptNumber());
        attempt.setRequestedBy(risk.getRequestedBy());
        attempt.setScanInput(risk.getScanInput());
        attempt.setStatus(RiskStatus.RUNNING);
        attempt.setStartedAt(now);
        attempts.save(attempt);
        audit(risk, Action.RISK_STARTED, RiskStatus.QUEUED, SCANNER_ACTOR, risk.getAttemptNumber(), null, null);
        return new Claim(postId, revisionId, risk.getAttemptNumber(), risk.getScanInput());
    }

    @Transactional
    public void complete(Claim claim, Result result) {
        BlogPost post = posts.findByIdForUpdate(claim.postId()).orElse(null);
        if (post == null) return;
        BlogRevisionRisk risk = runningClaim(claim);
        if (risk == null) return;
        Instant now = Instant.now();
        BlogRiskAttempt attempt = currentAttempt(risk);
        attempt.setResultJson(result.json());
        attempt.setFinishedAt(now);
        attempt.setStatus(RiskStatus.COMPLETE);
        risk.setStatus(RiskStatus.COMPLETE);
        risk.setDueAt(null);
        risk.setErrorCode(null);
        risk.setAssessmentAttempt(attempt.getAttemptNumber());
        risk.setRiskLevel(result.level());
        risk.setRiskScore(result.score());
        risk.setComplete(result.complete());
        risk.setRulesetVersion(result.rulesetVersion());
        risk.setAssessedAt(now);
        audit(risk, Action.RISK_COMPLETED, RiskStatus.RUNNING, SCANNER_ACTOR, risk.getAttemptNumber(), result, null);
        if (result.level() == RiskLevel.HIGH && !risk.isHighNotified() && post.getDeletedAt() == null) {
            risk.setHighNotified(true);
            publisher.publishEvent(new BlogDomainEvent(BlogDomainEvent.Type.RISK_HIGH, post.getId(), post.getSlug(),
                    risk.getRevisionId(), null, post.getOrganizerId(), post.getAuthorType().name(), null, LocalDateTime.now()));
        }
    }

    @Transactional
    public void fail(Claim claim, String errorCode, boolean retryable) {
        if (posts.findByIdForUpdate(claim.postId()).isEmpty()) return;
        BlogRevisionRisk risk = runningClaim(claim);
        if (risk != null) recordFailure(risk, errorCode, retryable, Instant.now());
    }

    private BlogRevisionRisk runningClaim(Claim claim) {
        return risks.findById(claim.revisionId()).filter(r -> r.getStatus() == RiskStatus.RUNNING
                && r.getAttemptNumber() == claim.attemptNumber() && r.getPostId().equals(claim.postId())).orElse(null);
    }

    private BlogRiskAttempt currentAttempt(BlogRevisionRisk risk) {
        return attempts.findByRevisionIdAndAttemptNumber(risk.getRevisionId(), risk.getAttemptNumber()).orElseThrow();
    }

    private void recordFailure(BlogRevisionRisk risk, String errorCode, boolean retryable, Instant now) {
        BlogRiskAttempt attempt = currentAttempt(risk);
        attempt.setStatus(RiskStatus.FAILED);
        attempt.setFinishedAt(now);
        attempt.setErrorCode(errorCode);
        risk.setStatus(RiskStatus.FAILED);
        risk.setDueAt(null);
        risk.setErrorCode(errorCode);
        audit(risk, Action.RISK_FAILED, RiskStatus.RUNNING, SCANNER_ACTOR, attempt.getAttemptNumber(), null, errorCode);
        if (retryable && risk.getAttemptsInRun() < MAX_ATTEMPTS) {
            risk.setStatus(RiskStatus.QUEUED);
            risk.setDueAt(now.plusSeconds(5L * risk.getAttemptsInRun()));
            audit(risk, Action.RISK_QUEUED, RiskStatus.FAILED, SCANNER_ACTOR, null, null, null);
        }
    }

    public Map<String, RiskSummary> summaries(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return risks.findSummaries(ids).stream().collect(Collectors.toMap(BlogRiskRepository.Summary::getRevisionId,
                r -> new RiskSummary(r.getRevisionId(), r.getStatus(), r.getRiskLevel(), r.getRiskScore(), r.getComplete(),
                        r.getAssessedAt(), r.getRulesetVersion())));
    }

    private Map<String, Object> detailPayload(String revisionId, BlogRevisionRisk risk) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (risk != null && risk.getAssessmentAttempt() != null) {
            BlogRiskAttempt assessment = attempts.findByRevisionIdAndAttemptNumber(revisionId, risk.getAssessmentAttempt()).orElseThrow();
            try {
                data.putAll(JSON.readValue(assessment.getResultJson(), new TypeReference<Map<String, Object>>() {}));
                data.put("stored", true);
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Invalid stored Blog scan response", ex);
            }
        }
        data.put("revisionId", revisionId);
        data.put("status", risk == null ? RiskStatus.UNSCORED : risk.getStatus());
        if (risk != null && risk.getAssessedAt() != null) data.put("assessed_at", risk.getAssessedAt().toString());
        if (risk != null && risk.getErrorCode() != null) data.put("errorCode", risk.getErrorCode());
        return data;
    }

    private String snapshot(String postId, Loaded loaded) {
        BlogRevision revision = loaded.revision();
        var input = JSON.createObjectNode();
        input.put("postId", postId).put("revisionId", revision.getId())
                .put("title", revision.getTitle()).put("excerpt", revision.getExcerpt());
        String storedContent = revision.getContentJson();
        if (storedContent != null) {
            try {
                // PostgreSQL JSONB adds whitespace when returned as text.
                input.set("content", JSON.readTree(storedContent));
            } catch (JsonProcessingException ex) {
                // Keep a corrupt legacy revision reviewable; the scanner will reject its content.
                input.put("content", storedContent);
            }
        }
        var names = input.putArray("tags");
        tags.findAllById(loaded.tagIds()).stream().map(Tag::getName).sorted().forEach(names::add);
        var facts = input.putArray("events");
        if (!loaded.eventIds().isEmpty()) {
            Map<String, Event> byId = events.findByIdInWithOrganizers(loaded.eventIds()).stream()
                    .collect(Collectors.toMap(Event::getId, event -> event));
            for (String eventId : loaded.eventIds()) {
                var fact = facts.addObject().put("id", eventId);
                Event event = byId.get(eventId);
                if (event == null) continue;
                fact.put("title", eventText(event.getTitle(), 300)).put("locationName", eventText(event.getLocationName(), 500))
                        .put("address", eventText(event.getAddress(), 1_000));
                if (event.getStartTime() != null) fact.put("startTime", event.getStartTime().toString());
                if (event.getEndTime() != null) fact.put("endTime", event.getEndTime().toString());
                Double price = event.getMinPrice();
                if (price != null && Double.isFinite(price) && price >= 0) fact.put("minPrice", price);
                String primary = OrganizerAccessService.resolvePrimaryOrganizerId(event);
                if (primary != null && event.getOrganizers() != null) {
                    event.getOrganizers().stream().filter(org -> primary.equals(org.getId())).map(EventOrganizer::getName)
                            .map(name -> eventText(name, 300))
                            .filter(Objects::nonNull).findFirst().ifPresent(name -> fact.put("organizerName", name));
                }
            }
        }
        return input.toString();
    }

    private static String eventText(String value, int maxLength) {
        return value == null || value.isBlank() || value.codePointCount(0, value.length()) > maxLength ? null : value;
    }

    private void audit(BlogRevisionRisk risk, Action action, RiskStatus previous, String actor, Integer attempt, Result result, String errorCode) {
        ModerationLog entry = new ModerationLog();
        entry.setPostId(risk.getPostId());
        entry.setRevisionId(risk.getRevisionId());
        entry.setAction(action);
        entry.setPerformedBy(actor);
        entry.setPreviousStatus(previous.name());
        entry.setNewStatus(risk.getStatus().name());
        entry.setRiskAttempt(attempt);
        entry.setErrorCode(errorCode);
        if (result != null) {
            entry.setRiskLevel(result.level().name());
            entry.setRiskScore(result.score());
            entry.setRulesetVersion(result.rulesetVersion());
        }
        logs.save(entry);
    }

    private static void requireSubmitted(BlogPost post, BlogRevision revision) {
        if (!post.getId().equals(revision.getPostId()) || post.getDeletedAt() != null || post.getAuthorType() != AuthorType.ORGANIZER
                || revision.getSubmittedAt() == null || revision.getStatus() == RevisionStatus.DRAFT) {
            throw notFound();
        }
    }

    private static BlogException notFound() {
        return new BlogException(HttpStatus.NOT_FOUND, "BLOG_REVISION_NOT_FOUND");
    }
}
