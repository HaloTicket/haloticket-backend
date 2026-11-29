package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.ModerationLogDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface ModerationLogRepository extends MongoRepository<ModerationLogDocument, String> {

    List<ModerationLogDocument> findByTargetTypeAndTargetIdOrderByCreatedAtDescIdAsc(
            ReportTargetType targetType, String targetId);
}
