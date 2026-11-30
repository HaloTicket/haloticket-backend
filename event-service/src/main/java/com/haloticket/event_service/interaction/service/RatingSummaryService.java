package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.interaction.document.RatingSummaryDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.RatingSummaryDto;
import com.haloticket.event_service.interaction.model.InteractionModel.RatingTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.RatingSummaryRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.mongodb.client.result.UpdateResult;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Tổng hợp điểm đánh giá từ nguồn gốc {@code reviews} (chỉ tính {@code PUBLISHED}).
 * Điểm của Ban tổ chức được tính trực tiếp từ toàn bộ Review hợp lệ thuộc các sự kiện của Ban tổ chức (weighted sum).
 */
@Service
@RequiredArgsConstructor
public class RatingSummaryService {

    private static final int MAX_CAS_ATTEMPTS = 16;

    private final ReviewRepository reviewRepository;
    private final RatingSummaryRepository ratingSummaryRepository;
    private final MongoTemplate mongoTemplate;
    private final InteractionPublicCache cache;
    private volatile BiConsumer<RatingTargetType, String> beforeCasWriteHook;

    void setBeforeCasWriteHook(BiConsumer<RatingTargetType, String> hook) {
        this.beforeCasWriteHook = hook;
    }

    public void recomputeForReview(String eventId, String organizerId) {
        if (eventId != null && !eventId.isBlank()) {
            recomputeEventSummary(eventId);
        }
        if (organizerId != null && !organizerId.isBlank()) {
            recomputeOrganizerSummary(organizerId);
        }
    }

    public RatingSummaryDocument recomputeEventSummary(String eventId) {
        RatingSummaryDocument res = recomputeWithCas(RatingTargetType.EVENT, eventId,
                () -> reviewRepository.findByEventIdAndStatus(eventId, ReviewStatus.PUBLISHED));
        cache.evictEvent(eventId);
        return res;
    }

    public RatingSummaryDocument recomputeOrganizerSummary(String organizerId) {
        RatingSummaryDocument res = recomputeWithCas(RatingTargetType.ORGANIZER, organizerId,
                () -> reviewRepository.findByOrganizerIdAndStatus(organizerId, ReviewStatus.PUBLISHED));
        cache.evictOrganizer(organizerId);
        return res;
    }

    public RatingSummaryDto getEventSummary(String eventId) {
        return cache.getOrLoadEventSummary(eventId, () -> toDto(RatingTargetType.EVENT, eventId,
                ratingSummaryRepository.findByTargetTypeAndTargetId(RatingTargetType.EVENT, eventId).orElse(null)));
    }

    public RatingSummaryDto getOrganizerSummary(String organizerId) {
        return cache.getOrLoadOrganizerSummary(organizerId, () -> toDto(RatingTargetType.ORGANIZER, organizerId,
                ratingSummaryRepository.findByTargetTypeAndTargetId(RatingTargetType.ORGANIZER, organizerId).orElse(null)));
    }

    private RatingSummaryDocument recomputeWithCas(RatingTargetType targetType, String targetId,
                                                 Supplier<List<ReviewDocument>> reviewSupplier) {
        for (int attempt = 1; attempt <= MAX_CAS_ATTEMPTS; attempt++) {
            RatingSummaryDocument existing = ratingSummaryRepository
                    .findByTargetTypeAndTargetId(targetType, targetId)
                    .orElse(null);
            List<ReviewDocument> reviews = reviewSupplier.get();

            Map<String, Long> dist = emptyDistribution();
            long total = 0;
            long sum = 0;
            long positive = 0;
            for (ReviewDocument r : reviews) {
                if (r.getRating() == null) continue;
                int stars = r.getRating();
                if (stars < 1 || stars > 5) continue;
                total++;
                sum += stars;
                if (stars >= 4) positive++;
                String key = String.valueOf(stars);
                dist.put(key, dist.get(key) + 1);
            }
            Double average = total == 0 ? null : Math.round((sum * 10.0) / total) / 10.0;
            Instant now = Instant.now();

            BiConsumer<RatingTargetType, String> hook = this.beforeCasWriteHook;
            if (hook != null) {
                hook.accept(targetType, targetId);
            }

            if (existing == null) {
                RatingSummaryDocument doc = RatingSummaryDocument.builder()
                        .targetType(targetType)
                        .targetId(targetId)
                        .totalReviews(total)
                        .ratingSum(sum)
                        .averageRating(average)
                        .distribution(dist)
                        .positiveReviews(positive)
                        .revision(1L)
                        .updatedAt(now)
                        .build();
                try {
                    return mongoTemplate.insert(doc);
                } catch (DuplicateKeyException ignored) {
                    continue;
                }
            }

            Long expectedRevision = existing.getRevision();
            long nextRevision = (expectedRevision == null ? 0L : expectedRevision) + 1L;
            Criteria criteria = Criteria.where("targetType").is(targetType).and("targetId").is(targetId);
            if (expectedRevision == null) {
                criteria = criteria.and("revision").is(null);
            } else {
                criteria = criteria.and("revision").is(expectedRevision);
            }
            Update update = new Update()
                    .set("totalReviews", total)
                    .set("ratingSum", sum)
                    .set("averageRating", average)
                    .set("distribution", dist)
                    .set("positiveReviews", positive)
                    .set("revision", nextRevision)
                    .set("updatedAt", now);
            UpdateResult res = mongoTemplate.updateFirst(new Query(criteria), update, RatingSummaryDocument.class);
            if (res.getModifiedCount() == 1L) {
                return RatingSummaryDocument.builder()
                        .id(existing.getId())
                        .targetType(targetType)
                        .targetId(targetId)
                        .totalReviews(total)
                        .ratingSum(sum)
                        .averageRating(average)
                        .distribution(dist)
                        .positiveReviews(positive)
                        .revision(nextRevision)
                        .updatedAt(now)
                        .build();
            }
        }
        throw new IllegalStateException("Failed to recompute rating summary after "
                + MAX_CAS_ATTEMPTS + " concurrent attempts for " + targetType + ":" + targetId);
    }

    private static RatingSummaryDto toDto(RatingTargetType type, String targetId, RatingSummaryDocument doc) {
        if (doc == null) {
            return new RatingSummaryDto(type.name(), targetId, 0, 0, null, emptyDistribution(), 0, null, null);
        }
        Map<String, Long> dist = emptyDistribution();
        if (doc.getDistribution() != null) {
            doc.getDistribution().forEach((k, v) -> {
                if (dist.containsKey(k) && v != null) dist.put(k, v);
            });
        }
        Double positiveRate = doc.getTotalReviews() == 0
                ? null
                : Math.round((doc.getPositiveReviews() * 1000.0) / doc.getTotalReviews()) / 10.0;
        return new RatingSummaryDto(
                type.name(),
                targetId,
                doc.getTotalReviews(),
                doc.getRatingSum(),
                doc.getTotalReviews() == 0 ? null : doc.getAverageRating(),
                dist,
                doc.getPositiveReviews(),
                positiveRate,
                doc.getUpdatedAt()
        );
    }

    private static Map<String, Long> emptyDistribution() {
        Map<String, Long> dist = new LinkedHashMap<>();
        dist.put("5", 0L);
        dist.put("4", 0L);
        dist.put("3", 0L);
        dist.put("2", 0L);
        dist.put("1", 0L);
        return dist;
    }
}
