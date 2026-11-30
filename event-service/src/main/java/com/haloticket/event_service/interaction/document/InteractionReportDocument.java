package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.ReportReason;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportResolutionAction;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Báo cáo vi phạm đối với Review, Phản hồi BTC hoặc Bình luận/Hỏi đáp (collection {@code interaction_reports}). */
@Document("interaction_reports")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InteractionReportDocument {

    @Id
    private String id;

    private ReportTargetType targetType;
    private String targetId;
    private long targetVersion;
    private String reporterId;
    private ReportReason reason;
    private String description;
    private ReportStatus status;
    private Resolution resolution;
    private Instant createdAt;
    private Instant updatedAt;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class Resolution {
        private String resolvedBy;
        private Instant resolvedAt;
        private ReportResolutionAction action;
        private String note;
    }
}
