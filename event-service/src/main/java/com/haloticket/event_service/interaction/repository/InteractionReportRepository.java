package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.InteractionReportDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface InteractionReportRepository extends MongoRepository<InteractionReportDocument, String> {

    Optional<InteractionReportDocument> findFirstByTargetTypeAndTargetIdAndReporterIdAndStatusAndTargetVersion(
            ReportTargetType targetType, String targetId, String reporterId, ReportStatus status, long targetVersion);

    List<InteractionReportDocument> findByTargetTypeAndTargetIdOrderByCreatedAtDescIdAsc(
            ReportTargetType targetType, String targetId);

    List<InteractionReportDocument> findByTargetTypeAndTargetIdAndStatus(
            ReportTargetType targetType, String targetId, ReportStatus status);

    long countByTargetTypeAndTargetIdAndStatus(
            ReportTargetType targetType, String targetId, ReportStatus status);

    long countByStatus(ReportStatus status);
}
