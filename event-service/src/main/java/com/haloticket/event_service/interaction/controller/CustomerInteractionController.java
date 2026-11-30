package com.haloticket.event_service.interaction.controller;

import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.service.CommentService;
import com.haloticket.event_service.interaction.service.InteractionMediaService;
import com.haloticket.event_service.interaction.service.ReportAndModerationService;
import com.haloticket.event_service.interaction.service.ReviewEligibilityService;
import com.haloticket.event_service.interaction.service.ReviewService;
import com.haloticket.event_service.shared.authz.CallerIds;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** Customer APIs cho Review, Review Eligibility, Helpful, Report và Comment/Q&A. */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class CustomerInteractionController {

    private final ReviewService reviewService;
    private final ReviewEligibilityService eligibilityService;
    private final CommentService commentService;
    private final ReportAndModerationService reportAndModerationService;
    private final InteractionMediaService mediaService;
    private final CallerIds callers;

    @PostMapping("/reviews/media/presign")
    public ResponseEntity<PresignReviewMediaResponse> presignReviewMedia(
            @RequestHeader("Authorization") String authorization,
            @RequestBody PresignReviewMediaRequest request) {
        return ResponseEntity.ok(mediaService.presignReviewImage(callers.userId(authorization), request));
    }

    @PostMapping(value = "/reviews/media/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ReviewMediaUploadResponse> uploadReviewMedia(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("file") MultipartFile file) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(mediaService.uploadReviewImage(callers.userId(authorization), file));
    }

    @GetMapping("/me/reviews")
    public ResponseEntity<PageResult<MyReviewItem>> listMyReviews(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String focusId) {
        return ResponseEntity.ok(reviewService.listMyReviews(callers.userId(authorization), page, pageSize, focusId));
    }

    @GetMapping("/me/reviews/eligible-events")
    public ResponseEntity<List<EligibleEventItem>> listEligibleEvents(
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(eligibilityService.getEligibleEvents(callers.userId(authorization)));
    }

    @GetMapping("/events/{eventId}/review-eligibility")
    public ResponseEntity<ReviewEligibilityResponse> getReviewEligibility(
            @PathVariable String eventId,
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(eligibilityService.verifyForUser(eventId, callers.userId(authorization)).response());
    }

    @PostMapping("/events/{eventId}/reviews")
    public ResponseEntity<MyReviewItem> createReview(
            @PathVariable String eventId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody CreateReviewRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(reviewService.createReview(eventId, callers.userId(authorization), request));
    }

    @PatchMapping("/reviews/{reviewId}")
    public ResponseEntity<MyReviewItem> updateReview(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody UpdateReviewRequest request) {
        return ResponseEntity.ok(reviewService.updateReview(reviewId, callers.userId(authorization), request));
    }

    @DeleteMapping("/reviews/{reviewId}")
    public ResponseEntity<Void> deleteReview(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization) {
        reviewService.deleteReview(reviewId, callers.userId(authorization));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/reviews/{reviewId}/helpful")
    public ResponseEntity<HelpfulStatusResponse> markHelpful(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(reviewService.toggleHelpful(reviewId, callers.userId(authorization), true));
    }

    @DeleteMapping("/reviews/{reviewId}/helpful")
    public ResponseEntity<HelpfulStatusResponse> unmarkHelpful(
            @PathVariable String reviewId,
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(reviewService.toggleHelpful(reviewId, callers.userId(authorization), false));
    }

    @PostMapping("/interactions/reports")
    public ResponseEntity<ReportItem> createReport(
            @RequestHeader("Authorization") String authorization,
            @RequestBody CreateReportRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(reportAndModerationService.createReport(callers.userId(authorization), request));
    }

    @PostMapping("/comments")
    public ResponseEntity<CommentItem> createComment(
            @RequestHeader("Authorization") String authorization,
            @RequestBody CreateCommentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(commentService.createComment(callers.userId(authorization), request));
    }

    @PatchMapping("/comments/{commentId}")
    public ResponseEntity<CommentItem> updateComment(
            @PathVariable String commentId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody UpdateCommentRequest request) {
        return ResponseEntity.ok(commentService.updateComment(
                commentId, callers.userId(authorization), request != null ? request.content() : null));
    }

    @PutMapping("/comments/{commentId}/like")
    public CommentLikeResponse likeComment(
            @PathVariable String commentId, @RequestHeader("Authorization") String authorization) {
        return commentService.setBlogCommentLike(commentId, callers.userId(authorization), true);
    }

    @DeleteMapping("/comments/{commentId}/like")
    public CommentLikeResponse unlikeComment(
            @PathVariable String commentId, @RequestHeader("Authorization") String authorization) {
        return commentService.setBlogCommentLike(commentId, callers.userId(authorization), false);
    }

    @DeleteMapping("/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(
            @PathVariable String commentId,
            @RequestHeader("Authorization") String authorization) {
        commentService.deleteComment(commentId, callers.userId(authorization));
        return ResponseEntity.noContent().build();
    }
}
