package com.haloticket.event_service.interaction.model;

/** Các enum miền nghiệp vụ của Interaction Module (Review, Comment, Report, Rating Summary, Moderation). */
public final class InteractionModel {

    private InteractionModel() {}

    public enum ReviewStatus {
        PUBLISHED, HIDDEN, DELETED
    }

    public enum ReplyStatus {
        PUBLISHED, HIDDEN, DELETED
    }

    public enum CommentTargetType {
        BLOG_POST, EVENT
    }

    public enum CommentAuthorType {
        USER, ORGANIZER, ADMIN
    }

    public enum CommentStatus {
        PUBLISHED, HIDDEN, DELETED
    }

    public enum ReportTargetType {
        REVIEW, REVIEW_REPLY, COMMENT
    }

    public enum ReportReason {
        SPAM,
        ABUSIVE_LANGUAGE,
        INAPPROPRIATE_CONTENT,
        PERSONAL_INFORMATION,
        FAKE_REVIEW,
        IRRELEVANT,
        OTHER
    }

    public enum ReportStatus {
        PENDING, RESOLVED, DISMISSED
    }

    public enum ReportResolutionAction {
        HIDE_CONTENT, DISMISS
    }

    public enum RatingTargetType {
        EVENT, ORGANIZER
    }

    public enum ReactionTargetType {
        REVIEW, COMMENT
    }

    public enum ReactionType {
        HELPFUL, LIKE
    }

    public enum ModerationAction {
        HIDE, RESTORE, REPORT_RESOLVE, REPORT_DISMISS
    }
}
