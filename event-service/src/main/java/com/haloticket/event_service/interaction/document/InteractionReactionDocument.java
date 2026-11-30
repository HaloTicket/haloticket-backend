package com.haloticket.event_service.interaction.document;

import com.haloticket.event_service.interaction.model.InteractionModel.ReactionTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReactionType;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Tương tác hữu ích (collection {@code interaction_reactions}). */
@Document("interaction_reactions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InteractionReactionDocument {

    @Id
    private String id;

    private ReactionTargetType targetType;
    private String targetId;
    private String userId;
    private ReactionType type;
    private Instant createdAt;
}
