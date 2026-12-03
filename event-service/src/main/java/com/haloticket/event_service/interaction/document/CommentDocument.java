package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.CommentAuthorType;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Bình luận Blog và Hỏi đáp sự kiện (collection {@code comments}), không gắn Rating. */
@Document("comments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CommentDocument implements RiskSubject {

    @Id
    private String id;

    private CommentTargetType targetType;
    private String targetId;
    private String organizerId;

    private String authorId;
    private CommentAuthorType authorType;

    private String parentId;
    private String rootId;
    private String replyToCommentId;
    private String replyToUserId;

    private String content;
    private InteractionRisk risk;
    private CommentStatus status;
    private long replyCount;
    private long pendingReportCount;
    private long version;
    private String hiddenReason;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant deletedAt;
}
