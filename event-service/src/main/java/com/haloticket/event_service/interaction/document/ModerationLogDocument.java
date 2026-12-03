package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.ModerationAction;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Nhật ký kiểm duyệt nội dung và xử lý báo cáo (collection {@code moderation_logs}). */
@Document("moderation_logs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ModerationLogDocument {

    @Id
    private String id;

    private ReportTargetType targetType;
    private String targetId;
    private String actorId;
    private ModerationAction action;
    private String previousStatus;
    private String newStatus;
    private String reason;
    private Instant createdAt;
    private String riskId;
    private Integer riskScore;
    private String riskLevel;
}
