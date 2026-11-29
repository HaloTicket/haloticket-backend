package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.InteractionReactionDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReactionTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReactionType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface InteractionReactionRepository extends MongoRepository<InteractionReactionDocument, String> {

    Optional<InteractionReactionDocument> findByTargetTypeAndTargetIdAndUserIdAndType(
            ReactionTargetType targetType, String targetId, String userId, ReactionType type);

    List<InteractionReactionDocument> findByTargetTypeAndTargetIdInAndUserIdAndType(
            ReactionTargetType targetType, Collection<String> targetIds, String userId, ReactionType type);

    long countByTargetTypeAndTargetIdAndType(
            ReactionTargetType targetType, String targetId, ReactionType type);
}
