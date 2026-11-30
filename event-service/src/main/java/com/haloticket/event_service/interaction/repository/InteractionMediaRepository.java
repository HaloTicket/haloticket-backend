package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.InteractionMediaDocument;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface InteractionMediaRepository extends MongoRepository<InteractionMediaDocument, String> {

    Optional<InteractionMediaDocument> findByObjectKey(String objectKey);

    List<InteractionMediaDocument> findByObjectKeyIn(Collection<String> objectKeys);

    List<InteractionMediaDocument> findByAttachedReviewId(String attachedReviewId);
}
