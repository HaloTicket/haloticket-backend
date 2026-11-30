package com.haloticket.event_service.interaction.repository;

import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReplyStatus;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ReviewReplyRepository extends MongoRepository<ReviewReplyDocument, String> {

    Optional<ReviewReplyDocument> findByReviewId(String reviewId);

    List<ReviewReplyDocument> findByReviewIdInAndStatus(Collection<String> reviewIds, ReplyStatus status);
}
