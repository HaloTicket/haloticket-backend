package com.haloticket.notification_service.service;

import com.haloticket.notification_service.enums.InboxCategory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Classifies notification types (including legacy records without an explicit {@code inboxCategory})
 * into {@link InboxCategory} and builds equivalent MongoDB query criteria.
 */
@Component
public class NotificationCategoryResolver {

    public static InboxCategory resolve(String type) {
        if (type == null || type.isBlank()) {
            return InboxCategory.SYSTEM;
        }
        String normalized = type.trim().toUpperCase(Locale.ROOT);
        if (isInteractionType(normalized)) {
            return InboxCategory.INTERACTION;
        }
        if (isBlogType(normalized)) {
            return InboxCategory.BLOG;
        }
        if (isFinanceType(normalized)) {
            return InboxCategory.FINANCE;
        }
        if (isEventType(normalized)) {
            return InboxCategory.EVENT;
        }
        return InboxCategory.SYSTEM;
    }

    public InboxCategory classify(String type) {
        return resolve(type);
    }

    public static Criteria matchesCategory(InboxCategory category) {
        if (category == null) {
            throw new IllegalArgumentException("Category must not be null");
        }
        return new Criteria().orOperator(
                Criteria.where("inboxCategory").is(category),
                new Criteria().andOperator(
                        Criteria.where("inboxCategory").is(null),
                        legacyTypeCriteria(category)
                )
        );
    }

    private static Criteria legacyTypeCriteria(InboxCategory category) {
        return switch (category) {
            case INTERACTION -> Criteria.where("type")
                    .regex("^(REVIEW_|EVENT_QUESTION_|BLOG_COMMENT_|COMMENT_|INTERACTION_|REPORT_)", "i");
            case BLOG -> new Criteria().orOperator(
                    Criteria.where("type").regex("^FOLLOWED_POST_PUBLISHED$", "i"),
                    new Criteria().andOperator(
                            Criteria.where("type").regex("^BLOG_", "i"),
                            Criteria.where("type").not().regex("^BLOG_COMMENT_", "i")
                    )
            );
            case FINANCE -> Criteria.where("type")
                    .regex("^(PAYOUT_|PAYMENT_|REFUND_|RESALE_|ORDER_|SETTLEMENT_|WALLET_|INVOICE_|FINANCE_)", "i");
            case EVENT -> new Criteria().orOperator(
                    Criteria.where("type").regex(
                            "^(TICKETS_ISSUED|TICKET_CONFIRMATION|GIFT_INVITATION|GIFT_COMPLETED|GIFT_CANCELLED|ORGANIZER_ANNOUNCEMENT|FOLLOWED_EVENT_SALE_UPCOMING)$",
                            "i"),
                    new Criteria().andOperator(
                            Criteria.where("type").regex("^EVENT_", "i"),
                            Criteria.where("type").not().regex("^EVENT_QUESTION_", "i")
                    )
            );
            case SYSTEM -> new Criteria().norOperator(
                    legacyTypeCriteria(InboxCategory.INTERACTION),
                    legacyTypeCriteria(InboxCategory.BLOG),
                    legacyTypeCriteria(InboxCategory.FINANCE),
                    legacyTypeCriteria(InboxCategory.EVENT)
            );
        };
    }

    private static boolean isInteractionType(String normalized) {
        return normalized.startsWith("REVIEW_")
                || normalized.startsWith("EVENT_QUESTION_")
                || normalized.startsWith("BLOG_COMMENT_")
                || normalized.startsWith("COMMENT_")
                || normalized.startsWith("INTERACTION_")
                || normalized.startsWith("REPORT_");
    }

    private static boolean isBlogType(String normalized) {
        return "FOLLOWED_POST_PUBLISHED".equals(normalized) || normalized.startsWith("BLOG_");
    }

    private static boolean isFinanceType(String normalized) {
        return normalized.startsWith("PAYOUT_")
                || normalized.startsWith("PAYMENT_")
                || normalized.startsWith("REFUND_")
                || normalized.startsWith("RESALE_")
                || normalized.startsWith("ORDER_")
                || normalized.startsWith("SETTLEMENT_")
                || normalized.startsWith("WALLET_")
                || normalized.startsWith("INVOICE_")
                || normalized.startsWith("FINANCE_");
    }

    private static boolean isEventType(String normalized) {
        return "TICKETS_ISSUED".equals(normalized)
                || "TICKET_CONFIRMATION".equals(normalized)
                || "GIFT_INVITATION".equals(normalized)
                || "GIFT_COMPLETED".equals(normalized)
                || "GIFT_CANCELLED".equals(normalized)
                || "ORGANIZER_ANNOUNCEMENT".equals(normalized)
                || "FOLLOWED_EVENT_SALE_UPCOMING".equals(normalized)
                || normalized.startsWith("EVENT_");
    }
}
