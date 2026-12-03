package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.ReplyStatus;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Phản hồi chính thức của Ban tổ chức đối với một Review (collection {@code review_replies}). */
@Document("review_replies")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReviewReplyDocument implements RiskSubject {

    @Id
    private String id;

    private String reviewId;
    private String organizerId;
    private String authorId;
    private String content;
    private InteractionRisk risk;
    private ReplyStatus status;
    private long pendingReportCount;
    private long version;
    private String hiddenReason;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant deletedAt;
}
