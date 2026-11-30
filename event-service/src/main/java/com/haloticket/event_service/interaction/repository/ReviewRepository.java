package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ReviewRepository extends MongoRepository<ReviewDocument, String> {

    Optional<ReviewDocument> findByUserIdAndEventId(String userId, String eventId);

    List<ReviewDocument> findByEventIdAndStatus(String eventId, ReviewStatus status);

    List<ReviewDocument> findByEventIdAndStatusIn(String eventId, Collection<ReviewStatus> statuses);

    List<ReviewDocument> findByOrganizerIdAndStatus(String organizerId, ReviewStatus status);

    List<ReviewDocument> findByUserIdAndStatusIn(String userId, Collection<ReviewStatus> statuses);

    Page<ReviewDocument> findByUserIdAndStatusInOrderByCreatedAtDescIdAsc(
            String userId, Collection<ReviewStatus> statuses, Pageable pageable);

    long countByStatus(ReviewStatus status);

    long countByStatusInAndPendingReportCountGreaterThan(Collection<ReviewStatus> statuses, long minReports);
}
