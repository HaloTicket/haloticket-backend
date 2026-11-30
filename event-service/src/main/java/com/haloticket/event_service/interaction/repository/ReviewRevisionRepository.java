package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.ReviewRevisionDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface ReviewRevisionRepository extends MongoRepository<ReviewRevisionDocument, String> {

    List<ReviewRevisionDocument> findByReviewIdOrderByVersionDesc(String reviewId);
}
