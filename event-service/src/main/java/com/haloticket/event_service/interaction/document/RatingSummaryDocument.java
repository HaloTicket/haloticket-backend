package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.RatingTargetType;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.Map;

/** Tổng hợp điểm đánh giá theo Event hoặc Organizer (collection {@code rating_summaries}). */
@Document("rating_summaries")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RatingSummaryDocument {

    @Id
    private String id;

    private RatingTargetType targetType;
    private String targetId;

    private long totalReviews;
    private long ratingSum;
    private Double averageRating;
    private Map<String, Long> distribution;
    private long positiveReviews;
    private Long revision;
    private Instant updatedAt;
}
