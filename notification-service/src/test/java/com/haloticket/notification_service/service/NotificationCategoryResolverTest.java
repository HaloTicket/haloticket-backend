package com.haloticket.notification_service.service;

import com.haloticket.notification_service.enums.InboxCategory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationCategoryResolverTest {

    @Test
    void classifiesAllKnownAndLegacyTypesIntoExpectedCategories() {
        assertThat(NotificationCategoryResolver.resolve("BLOG_SUBMITTED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("BLOG_APPROVED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("BLOG_REJECTED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("BLOG_UNPUBLISHED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("BLOG_RESTORED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("BLOG_PUBLISHED")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve("FOLLOWED_POST_PUBLISHED")).isEqualTo(InboxCategory.BLOG);

        assertThat(NotificationCategoryResolver.resolve("BLOG_COMMENT_CREATED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("BLOG_COMMENT_REPLIED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("BLOG_COMMENT_LIKED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_CREATED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_REPLIED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_HELPFUL")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_HIDDEN")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_RESTORED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_REPLY_HIDDEN")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_REPLY_RESTORED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REVIEW_ELIGIBLE_REMINDER")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("EVENT_QUESTION_CREATED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("EVENT_QUESTION_REPLIED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("COMMENT_HIDDEN")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("COMMENT_RESTORED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("INTERACTION_REPORT_CREATED")).isEqualTo(InboxCategory.INTERACTION);
        assertThat(NotificationCategoryResolver.resolve("REPORT_RESOLVED")).isEqualTo(InboxCategory.INTERACTION);

        assertThat(NotificationCategoryResolver.resolve("PAYOUT_REQUESTED")).isEqualTo(InboxCategory.FINANCE);
        assertThat(NotificationCategoryResolver.resolve("PAYOUT_APPROVED")).isEqualTo(InboxCategory.FINANCE);
        assertThat(NotificationCategoryResolver.resolve("PAYMENT_EXCEPTION")).isEqualTo(InboxCategory.FINANCE);
        assertThat(NotificationCategoryResolver.resolve("RESALE_LISTING_ACTIVATED")).isEqualTo(InboxCategory.FINANCE);
        assertThat(NotificationCategoryResolver.resolve("RESALE_LISTING_FAILED")).isEqualTo(InboxCategory.FINANCE);
        assertThat(NotificationCategoryResolver.resolve("REFUND_COMPLETED")).isEqualTo(InboxCategory.FINANCE);

        assertThat(NotificationCategoryResolver.resolve("TICKETS_ISSUED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("TICKET_CONFIRMATION")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("GIFT_INVITATION")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("GIFT_COMPLETED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("GIFT_CANCELLED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("ORGANIZER_ANNOUNCEMENT")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("FOLLOWED_EVENT_SALE_UPCOMING")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("EVENT_APPROVED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("EVENT_UPDATE_APPROVED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("EVENT_REJECTED")).isEqualTo(InboxCategory.EVENT);
        assertThat(NotificationCategoryResolver.resolve("EVENT_REMINDER")).isEqualTo(InboxCategory.EVENT);

        assertThat(NotificationCategoryResolver.resolve("SYSTEM_ANNOUNCEMENT")).isEqualTo(InboxCategory.SYSTEM);
        assertThat(NotificationCategoryResolver.resolve("EKYC_RESULT")).isEqualTo(InboxCategory.SYSTEM);
        assertThat(NotificationCategoryResolver.resolve("GENERAL")).isEqualTo(InboxCategory.SYSTEM);
        assertThat(NotificationCategoryResolver.resolve("  blog_approved ")).isEqualTo(InboxCategory.BLOG);
        assertThat(NotificationCategoryResolver.resolve(null)).isEqualTo(InboxCategory.SYSTEM);
        assertThat(NotificationCategoryResolver.resolve("")).isEqualTo(InboxCategory.SYSTEM);
        assertThat(NotificationCategoryResolver.resolve("UNKNOWN_CUSTOM")).isEqualTo(InboxCategory.SYSTEM);
    }
}
