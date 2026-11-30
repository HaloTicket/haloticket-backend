package com.haloticket.event_service.interaction.controller;

import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.service.CommentService;
import com.haloticket.event_service.interaction.service.OrganizerReviewService;
import com.haloticket.event_service.shared.authz.CallerIds;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/** Organizer APIs cho quản lý Review tập trung, Review theo sự kiện, Phản hồi chính thức và Hỏi đáp sự kiện. */
@RestController
@RequestMapping("/api/organizer")
@RequiredArgsConstructor
public class OrganizerInteractionController {

    private final OrganizerReviewService organizerReviewService;
    private final CommentService commentService;
    private final CallerIds callers;

    @GetMapping("/reviews")
    public ResponseEntity<PageResult<OrganizerReviewItem>> listScopedReviews(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String replyStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "DESC") String sortDirection,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId) {
        return ResponseEntity.ok(organizerReviewService.listScopedReviews(
                callers.userId(authorization), organizerId, eventId, rating, replyStatus,
                keyword, dateFrom, dateTo, sortBy, sortDirection, page, pageSize, focusId));
    }

    @GetMapping("/reviews/summary")
    public ResponseEntity<OrganizerReviewSummaryDto> getScopedSummary(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId) {
        return ResponseEntity.ok(organizerReviewService.getScopedSummary(
                callers.userId(authorization), organizerId, eventId));
    }

    @GetMapping("/events/{eventId}/reviews")
    public ResponseEntity<PageResult<OrganizerReviewItem>> listEventReviews(
            @PathVariable String eventId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String replyStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "DESC") String sortDirection,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId) {
        return ResponseEntity.ok(organizerReviewService.listEventReviewsForOrganizer(
                eventId, callers.userId(authorization), rating, replyStatus, keyword,
                dateFrom, dateTo, sortBy, sortDirection, page, pageSize, focusId));
    }

    @GetMapping("/events/{eventId}/questions")
    public ResponseEntity<PageResult<CommentItem>> listEventQuestions(
            @PathVariable String eventId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean answered,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId) {
        return ResponseEntity.ok(commentService.listEventQuestionsForOrganizer(
                eventId, callers.userId(authorization), keyword, answered, dateFrom, dateTo, page, pageSize, focusId));
    }

    @PostMapping("/reviews/{reviewId}/reply")
    public ResponseEntity<ReviewReplyDto> createReply(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ReplyRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(organizerReviewService.createReply(
                        reviewId, callers.userId(authorization), request != null ? request.content() : null));
    }

    @PatchMapping("/reviews/{reviewId}/reply")
    public ResponseEntity<ReviewReplyDto> updateReply(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ReplyRequest request) {
        return ResponseEntity.ok(organizerReviewService.updateReply(
                reviewId, callers.userId(authorization), request != null ? request.content() : null));
    }

    @DeleteMapping("/reviews/{reviewId}/reply")
    public ResponseEntity<Void> deleteReply(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization) {
        organizerReviewService.deleteReply(reviewId, callers.userId(authorization));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/questions/{questionId}/reply")
    public ResponseEntity<CommentItem> replyToQuestion(
            @PathVariable String questionId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ReplyRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(commentService.replyToQuestionAsOrganizer(
                        questionId, callers.userId(authorization), request != null ? request.content() : null));
    }
}
