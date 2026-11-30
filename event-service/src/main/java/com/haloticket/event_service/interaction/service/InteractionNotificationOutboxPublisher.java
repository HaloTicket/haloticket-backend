package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Bộ phát outbox định kỳ đẩy thông báo Interaction từ MongoDB sang Kafka với cơ chế lease nguyên tử an toàn đa instance. */
@Component
@RequiredArgsConstructor
@Slf4j
public class InteractionNotificationOutboxPublisher {

    public static final String DEFAULT_TOPIC = "haloticket.interaction.notification.v1";
    private static final long LEASE_DURATION_SECONDS = 60L;

    private final MongoTemplate mongoTemplate;
    private final KafkaTemplate<String, Object> kafka;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${interaction.notification.kafka-topic:" + DEFAULT_TOPIC + "}")
    private String topic = DEFAULT_TOPIC;

    @Value("${interaction.notification.outbox-batch-size:50}")
    private int batchSize = 50;

    @Scheduled(fixedDelayString = "${interaction.notification.outbox-poll-ms:1000}")
    public int publishDue() {
        int publishedCount = 0;
        int limit = Math.max(1, batchSize);
        for (int i = 0; i < limit; i++) {
            Instant now = Instant.now();
            String leaseToken = UUID.randomUUID().toString();
            Instant leaseUntil = now.plusSeconds(LEASE_DURATION_SECONDS);

            Criteria dueCriteria = new Criteria().andOperator(
                    Criteria.where("status").is(InteractionNotificationOutboxDocument.STATUS_PENDING),
                    Criteria.where("nextAttemptAt").lte(now),
                    new Criteria().orOperator(
                            Criteria.where("leaseUntil").isNull(),
                            Criteria.where("leaseUntil").lte(now)
                    )
            );
            Query claimQuery = Query.query(dueCriteria)
                    .with(Sort.by(Sort.Order.asc("createdAt"), Sort.Order.asc("_id")));
            Update claimUpdate = new Update()
                    .set("leaseUntil", leaseUntil)
                    .set("leaseToken", leaseToken);

            InteractionNotificationOutboxDocument item = mongoTemplate.findAndModify(
                    claimQuery,
                    claimUpdate,
                    FindAndModifyOptions.options().returnNew(true),
                    InteractionNotificationOutboxDocument.class);
            if (item == null) {
                break;
            }

            try {
                kafka.send(topic, item.getAggregateId(), mapper.readTree(item.getPayload())).get(10, TimeUnit.SECONDS);
                mongoTemplate.updateFirst(
                        Query.query(Criteria.where("_id").is(item.getId()).and("leaseToken").is(leaseToken)),
                        new Update()
                                .set("status", InteractionNotificationOutboxDocument.STATUS_PUBLISHED)
                                .set("publishedAt", Instant.now())
                                .unset("leaseUntil")
                                .unset("leaseToken"),
                        InteractionNotificationOutboxDocument.class);
                publishedCount++;
            } catch (Exception failure) {
                int nextRetry = item.getRetryCount() + 1;
                long backoffSeconds = Math.min(300L, 1L << Math.min(8, nextRetry));
                Instant nextAttemptAt = Instant.now().plusSeconds(backoffSeconds);
                mongoTemplate.updateFirst(
                        Query.query(Criteria.where("_id").is(item.getId()).and("leaseToken").is(leaseToken)),
                        new Update()
                                .set("retryCount", nextRetry)
                                .set("nextAttemptAt", nextAttemptAt)
                                .unset("leaseUntil")
                                .unset("leaseToken"),
                        InteractionNotificationOutboxDocument.class);
                log.warn("Phát outbox thông báo Interaction thất bại cho {} (lần thử {})",
                        item.getEventKey(), nextRetry, failure);
            }
        }
        return publishedCount;
    }
}
