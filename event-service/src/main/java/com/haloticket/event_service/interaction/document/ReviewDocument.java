package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.List;

/** Đánh giá sự kiện của khách hàng đã tham dự thực tế (collection {@code reviews}). */
@Document("reviews")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReviewDocument implements RiskSubject {

    @Id
    private String id;

    private String userId;
    private String eventId;
    private String organizerId;

    private AttendanceReference attendanceReference;

    private Integer rating;
    private String content;
    private List<MediaItem> media;
    private InteractionRisk risk;

    private ReviewStatus status;
    private long helpfulCount;
    private long replyCount;
    private long pendingReportCount;
    private long version;

    private String hiddenReason;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant deletedAt;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class AttendanceReference {
        private String ticketId;
        private String showtimeId;
        private Instant verifiedAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class MediaItem {
        private String objectKey;
        private String type;
        private String url;
    }
}
