package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Collection;
import java.util.List;

public interface CommentRepository extends MongoRepository<CommentDocument, String> {

    List<CommentDocument> findByTargetTypeAndTargetIdAndStatusAndParentIdIsNullOrderByCreatedAtDescIdAsc(
            CommentTargetType targetType, String targetId, CommentStatus status);

    List<CommentDocument> findByParentIdInAndStatusOrderByCreatedAtAscIdAsc(
            Collection<String> parentIds, CommentStatus status);

    long countByStatus(CommentStatus status);

    long countByStatusInAndPendingReportCountGreaterThan(Collection<CommentStatus> statuses, long minReports);
}
