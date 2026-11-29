package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.RatingSummaryDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.RatingTargetType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface RatingSummaryRepository extends MongoRepository<RatingSummaryDocument, String> {

    Optional<RatingSummaryDocument> findByTargetTypeAndTargetId(RatingTargetType targetType, String targetId);
}
