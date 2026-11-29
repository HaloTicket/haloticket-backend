package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface InteractionNotificationOutboxRepository extends MongoRepository<InteractionNotificationOutboxDocument, String> {

    boolean existsByEventKey(String eventKey);

    List<InteractionNotificationOutboxDocument> findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByCreatedAtAsc(
            String status, Instant now);
}
