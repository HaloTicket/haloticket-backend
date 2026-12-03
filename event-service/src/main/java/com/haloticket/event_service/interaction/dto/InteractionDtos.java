package com.haloticket.event_service.interaction.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Toàn bộ DTO request/response của Interaction Module (Review, Rating Summary, Q&A, Blog Comment, Report, Moderation). */
public final class InteractionDtos {

    private InteractionDtos() {}

    public record PageResult<T>(
            List<T> items,
            int page,
            int pageSize,
            long totalItems,
            int totalPages
    ) {}

    public record MediaItemDto(
            String objectKey,
            String type,
            String url
    ) {}

    public record MediaInputDto(
            String objectKey,
            String type
    ) {}

    public record ReviewReplyDto(
            String id,
            String reviewId,
            String organizerId,
            String organizerName,
            String organizerLogo,
            boolean organizerVerified,
            String content,
            String status,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record PublicReviewItem(
            String id,
            String eventId,
            String eventTitle,
            String eventThumbnail,
            String organizerId,
            String organizerName,
            String reviewerName,
            String reviewerAvatar,
            boolean attendanceVerified,
            Integer rating,
            String content,
            List<MediaItemDto> media,
            String status,
            long helpfulCount,
            boolean viewerMarkedHelpful,
            ReviewReplyDto reply,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record MyReviewItem(
            String id,
            String eventId,
            String eventTitle,
            String eventThumbnail,
            String organizerId,
            String organizerName,
            String organizerSlug,
            boolean attendanceVerified,
            Instant verifiedAt,
            Integer rating,
            String content,
            List<MediaItemDto> media,
            String status,
            String hiddenReason,
            long helpfulCount,
            ReviewReplyDto reply,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record RatingSummaryDto(
            String targetType,
            String targetId,
            long totalReviews,
            long ratingSum,
            Double averageRating,
            Map<String, Long> distribution,
            long positiveReviews,
            Double positiveRate,
            Instant updatedAt
    ) {}

    public record ReviewEligibilityResponse(
            boolean eligible,
            String reasonCode,
            String existingReviewId,
            boolean canEdit,
            Instant eligibleAt,
            boolean attendanceVerified
    ) {}

    public record EligibleEventItem(
            String eventId,
            String eventTitle,
            String eventThumbnail,
            String organizerId,
            String organizerName,
            Instant attendedAt,
            Instant eligibleAt,
            boolean attendanceVerified
    ) {}

    public record CreateReviewRequest(
            Integer rating,
            String content,
            List<MediaInputDto> media
    ) {}

    public record UpdateReviewRequest(
            Integer rating,
            String content,
            List<MediaInputDto> media
    ) {}

    public record HelpfulStatusResponse(
            String reviewId,
            long helpfulCount,
            boolean helpful
    ) {}

    public record OrganizerReviewItem(
            String id,
            String eventId,
            String eventTitle,
            String eventThumbnail,
            String organizerId,
            String organizerName,
            String reviewerName,
            boolean attendanceVerified,
            Integer rating,
            String content,
            List<MediaItemDto> media,
            String status,
            long helpfulCount,
            long pendingReportCount,
            boolean replied,
            ReviewReplyDto reply,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record OrganizerReviewSummaryDto(
            long totalReviews,
            Double averageRating,
            long repliedCount,
            long unrepliedCount,
            double replyRate
    ) {}

    public record ReplyRequest(String content) {}

    public record CommentItem(
            String id,
            String targetType,
            String targetId,
            String authorId,
            String authorName,
            String authorAvatar,
            String authorType,
            String organizerId,
            String organizerName,
            boolean organizerVerified,
            String parentId,
            String rootId,
            String content,
            String status,
            long replyCount,
            long likeCount,
            boolean viewerLiked,
            List<CommentItem> replies,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record CommentLikeResponse(long likeCount, boolean liked) {}

    public record CreateCommentRequest(
            String targetType,
            String targetId,
            String parentId,
            String content
    ) {}

    public record UpdateCommentRequest(String content) {}

    public record CreateReportRequest(
            String targetType,
            String targetId,
            String reason,
            String description
    ) {}

    public record ReportItem(
            String id,
            String targetType,
            String targetId,
            long targetVersion,
            String reporterId,
            String reporterName,
            String reason,
            String description,
            String status,
            String targetSnippet,
            String targetStatus,
            long pendingGroupCount,
            String resolvedBy,
            Instant resolvedAt,
            String resolutionAction,
            String resolutionNote,
            Instant createdAt,
            Instant updatedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> risk
    ) {}

    public record ResolveReportRequest(
            String action,
            String note,
            Boolean resolveAllForTarget
    ) {}

    public record ModerationActionRequest(String reason) {}

    public record AdminInteractionSummaryDto(
            long totalReviews,
            long publishedReviews,
            long reportedReviews,
            long hiddenReviews,
            long totalComments,
            long publishedComments,
            long reportedComments,
            long hiddenComments,
            long pendingReports
    ) {}

    public record AdminReviewItem(
            String id,
            String eventId,
            String eventTitle,
            String organizerId,
            String organizerName,
            String userId,
            String reviewerName,
            Integer rating,
            String content,
            List<MediaItemDto> media,
            String status,
            long pendingReportCount,
            long helpfulCount,
            boolean hasReply,
            Instant createdAt,
            Instant updatedAt,
            Map<String, Object> risk
    ) {}

    public record AdminCommentItem(
            String id,
            String targetType,
            String targetId,
            String targetTitle,
            String targetSlug,
            String targetOrganizerName,
            String targetAuthorName,
            String authorId,
            String authorName,
            String authorType,
            String content,
            String status,
            long pendingReportCount,
            long replyCount,
            Instant createdAt,
            Instant updatedAt,
            Map<String, Object> risk
    ) {}

    public record ModerationLogItem(
            String id,
            String targetType,
            String targetId,
            String actorId,
            String action,
            String previousStatus,
            String newStatus,
            String reason,
            Instant createdAt,
            String riskId,
            Integer riskScore,
            String riskLevel
    ) {}

    public record ReviewRevisionItem(
            String id,
            long version,
            Integer rating,
            String content,
            List<MediaItemDto> media,
            String editedBy,
            Instant createdAt
    ) {}

    public record AdminInteractionDetail(
            String targetType,
            String targetId,
            String status,
            String hiddenReason,
            String content,
            Integer rating,
            String authorId,
            String authorName,
            String eventId,
            String eventTitle,
            String organizerId,
            String organizerName,
            boolean attendanceVerified,
            List<MediaItemDto> media,
            ReviewReplyDto reply,
            List<ReportItem> reports,
            List<ReviewRevisionItem> revisions,
            List<ModerationLogItem> auditLogs,
            Instant createdAt,
            Instant updatedAt,
            Map<String, Object> risk,
            Map<String, Object> replyRisk
    ) {}

    public record PresignReviewMediaRequest(
            String contentType,
            Long contentLength
    ) {}

    public record PresignReviewMediaResponse(
            String objectKey,
            String uploadUrl,
            String publicUrl,
            Map<String, String> requiredHeaders,
            long expiresInSeconds
    ) {}

    public record ReviewMediaUploadResponse(
            String objectKey,
            String type,
            String url,
            Integer width,
            Integer height
    ) {}
}
