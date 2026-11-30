package com.haloticket.event_service.interaction.controller;

import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.service.CommentService;
import com.haloticket.event_service.interaction.service.RatingSummaryService;
import com.haloticket.event_service.interaction.service.ReviewService;
import com.haloticket.event_service.shared.authz.CallerIds;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Public APIs cho Review, Rating Summary, Event Q&A và Blog Comment. */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class PublicInteractionController {

    private final ReviewService reviewService;
    private final RatingSummaryService ratingSummaryService;
    private final CommentService commentService;
    private final EventOrganizerRepository organizerRepository;
    private final CallerIds callers;

    @GetMapping("/events/{eventId}/reviews")
    public ResponseEntity<PageResult<PublicReviewItem>> listEventReviews(
            @PathVariable String eventId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) Boolean hasMedia,
            @RequestParam(defaultValue = "newest") String sortBy,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok(reviewService.listEventReviews(
                eventId, rating, hasMedia, sortBy, page, pageSize, focusId, optionalUserId(authorization)));
    }

    @GetMapping("/events/{eventId}/rating-summary")
    public ResponseEntity<RatingSummaryDto> getEventRatingSummary(@PathVariable String eventId) {
        return ResponseEntity.ok(ratingSummaryService.getEventSummary(eventId));
    }

    @GetMapping("/organizers/{idOrSlug}/rating-summary")
    public ResponseEntity<RatingSummaryDto> getOrganizerRatingSummary(@PathVariable String idOrSlug) {
        EventOrganizer org = organizerRepository.findById(idOrSlug)
                .or(() -> organizerRepository.findBySlug(idOrSlug))
                .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        return ResponseEntity.ok(ratingSummaryService.getOrganizerSummary(org.getId()));
    }

    @GetMapping("/organizers/{idOrSlug}/reviews")
    public ResponseEntity<PageResult<PublicReviewItem>> listOrganizerReviews(
            @PathVariable String idOrSlug,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) Boolean hasMedia,
            @RequestParam(defaultValue = "newest") String sortBy,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok(reviewService.listOrganizerReviews(
                idOrSlug, eventId, rating, hasMedia, sortBy, page, pageSize, optionalUserId(authorization)));
    }

    @GetMapping("/events/{eventId}/questions")
    public ResponseEntity<PageResult<CommentItem>> listEventQuestions(
            @PathVariable String eventId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId) {
        return ResponseEntity.ok(commentService.listEventQuestions(eventId, keyword, page, pageSize, focusId));
    }

    @GetMapping("/blog/posts/{postId}/comments")
    public ResponseEntity<PageResult<CommentItem>> listBlogComments(
            @PathVariable String postId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(defaultValue = "newest") String sortBy,
            @RequestParam(required = false) String focusId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok(commentService.listBlogComments(postId, page, pageSize, sortBy, focusId, optionalUserId(authorization)));
    }

    private String optionalUserId(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        try {
            return callers.userId(authorization);
        } catch (Exception ignored) {
            return null;
        }
    }
}
