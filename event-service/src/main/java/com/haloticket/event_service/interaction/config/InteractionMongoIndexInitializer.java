package com.haloticket.event_service.interaction.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Component;

/** Tạo toàn bộ indexes MongoDB cho Interaction Module khi khởi động. */
@Component
@ConditionalOnProperty(name = "interaction.mongo.initialize", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class InteractionMongoIndexInitializer implements InitializingBean {

    private final MongoTemplate mongoTemplate;

    @Override
    public void afterPropertiesSet() {
        ensureIndexes(mongoTemplate);
    }

    public static void ensureIndexes(MongoTemplate mongo) {
        mongo.indexOps("organizer_follows").createIndex(new Index().on("organizerId", Sort.Direction.ASC)
                .on("followedAt", Sort.Direction.ASC).named("idx_organizer_follows_recipient_window"));

        // 1. reviews (5 indexes)
        IndexOperations reviews = mongo.indexOps("reviews");
        reviews.createIndex(new Index().on("userId", Sort.Direction.ASC).on("eventId", Sort.Direction.ASC)
                .unique().named("uk_reviews_user_event"));
        reviews.createIndex(new Index().on("eventId", Sort.Direction.ASC).on("status", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC).named("idx_reviews_event_status_created"));
        reviews.createIndex(new Index().on("organizerId", Sort.Direction.ASC).on("status", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC).named("idx_reviews_organizer_status_created"));
        reviews.createIndex(new Index().on("eventId", Sort.Direction.ASC).on("status", Sort.Direction.ASC)
                .on("rating", Sort.Direction.ASC).named("idx_reviews_event_status_rating"));
        reviews.createIndex(new Index().on("userId", Sort.Direction.ASC).on("createdAt", Sort.Direction.DESC)
                .named("idx_reviews_user_created"));

        // 2. review_replies (1 unique index)
        mongo.indexOps("review_replies").createIndex(
                new Index().on("reviewId", Sort.Direction.ASC).unique().named("uk_review_replies_review"));

        // 3. comments (2 indexes)
        IndexOperations comments = mongo.indexOps("comments");
        comments.createIndex(new Index().on("targetType", Sort.Direction.ASC).on("targetId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC).on("createdAt", Sort.Direction.DESC)
                .named("idx_comments_target_status_created"));
        comments.createIndex(new Index().on("parentId", Sort.Direction.ASC).on("createdAt", Sort.Direction.ASC)
                .named("idx_comments_parent_created"));

        // 4. rating_summaries (1 unique index)
        mongo.indexOps("rating_summaries").createIndex(
                new Index().on("targetType", Sort.Direction.ASC).on("targetId", Sort.Direction.ASC)
                        .unique().named("uk_rating_summaries_target"));

        // 5. interaction_reports (2 indexes)
        IndexOperations reports = mongo.indexOps("interaction_reports");
        reports.createIndex(new Index().on("status", Sort.Direction.ASC).on("createdAt", Sort.Direction.DESC)
                .named("idx_reports_status_created"));
        reports.createIndex(new Index().on("targetType", Sort.Direction.ASC).on("targetId", Sort.Direction.ASC)
                .on("reporterId", Sort.Direction.ASC).named("idx_reports_target_reporter"));

        // 6. interaction_reactions (1 unique index)
        mongo.indexOps("interaction_reactions").createIndex(
                new Index().on("targetType", Sort.Direction.ASC).on("targetId", Sort.Direction.ASC)
                        .on("userId", Sort.Direction.ASC).on("type", Sort.Direction.ASC)
                        .unique().named("uk_reactions_target_user_type"));

        // Supporting lookup indexes for logs & revisions
        mongo.indexOps("moderation_logs").createIndex(
                new Index().on("targetType", Sort.Direction.ASC).on("targetId", Sort.Direction.ASC)
                        .on("createdAt", Sort.Direction.DESC).named("idx_modlogs_target_created"));
        mongo.indexOps("review_revisions").createIndex(
                new Index().on("reviewId", Sort.Direction.ASC).on("version", Sort.Direction.DESC)
                        .named("idx_review_revisions_review_version"));

        // 7. interaction_media (2 indexes)
        IndexOperations media = mongo.indexOps("interaction_media");
        media.createIndex(new Index().on("objectKey", Sort.Direction.ASC).unique().named("uk_interaction_media_key"));
        media.createIndex(new Index().on("ownerUserId", Sort.Direction.ASC).on("createdAt", Sort.Direction.DESC)
                .named("idx_interaction_media_owner"));

        // 8. interaction_notification_outbox (2 indexes)
        IndexOperations outbox = mongo.indexOps("interaction_notification_outbox");
        outbox.createIndex(new Index().on("eventKey", Sort.Direction.ASC).unique().named("uk_interaction_outbox_key"));
        outbox.createIndex(new Index().on("status", Sort.Direction.ASC).on("nextAttemptAt", Sort.Direction.ASC)
                .named("idx_interaction_outbox_due"));

        for (String collection : new String[] {"reviews", "comments", "review_replies"}) {
            var scans = mongo.indexOps(collection);
            scans.createIndex(new Index().on("risk.status", Sort.Direction.ASC).on("risk.dueAt", Sort.Direction.ASC)
                    .named("idx_interaction_risk_due")
                    .partial(PartialIndexFilter.of(Criteria.where("risk.dueAt").exists(true))));
            scans.createIndex(new Index().on("risk.alertStatus", Sort.Direction.ASC).on("risk.assessedAt", Sort.Direction.DESC)
                    .named("idx_interaction_risk_alerts")
                    .partial(PartialIndexFilter.of(Criteria.where("risk.alertStatus").exists(true))));
        }
        log.debug("Ensured MongoDB indexes for Interaction Module.");
    }
}
