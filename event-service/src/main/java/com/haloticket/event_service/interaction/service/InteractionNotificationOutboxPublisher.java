package com.haloticket.event_service.interaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import com.haloticket.event_service.interaction.repository.InteractionNotificationOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bộ phát outbox định kỳ đẩy thông báo Interaction từ MongoDB sang Kafka. */
@Component
@RequiredArgsConstructor
@Slf4j
public class InteractionNotificationOutboxPublisher {

    public static final String DEFAULT_TOPIC = "haloticket.interaction.notification.v1";

    private final InteractionNotificationOutboxRepository repository;
    private final KafkaTemplate<String, Object> kafka;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${interaction.notification.kafka-topic:" + DEFAULT_TOPIC + "}")
    private String topic = DEFAULT_TOPIC;

    @Scheduled(fixedDelayString = "${interaction.notification.outbox-poll-ms:1000}")
    public int publishDue() {
        List<InteractionNotificationOutboxDocument> due = repository
                .findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByCreatedAtAsc(
                        InteractionNotificationOutboxDocument.STATUS_PENDING, Instant.now());
        int publishedCount = 0;
        for (InteractionNotificationOutboxDocument item : due) {
            try {
                kafka.send(topic, item.getAggregateId(), mapper.readTree(item.getPayload())).get(10, TimeUnit.SECONDS);
                item.setStatus(InteractionNotificationOutboxDocument.STATUS_PUBLISHED);
                item.setPublishedAt(Instant.now());
                repository.save(item);
                publishedCount++;
            } catch (Exception failure) {
                item.setRetryCount(item.getRetryCount() + 1);
                item.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300L, 1L << Math.min(8, item.getRetryCount()))));
                repository.save(item);
                log.warn("Phát outbox thông báo Interaction thất bại cho {} (lần thử {})",
                        item.getEventKey(), item.getRetryCount(), failure);
            }
        }
        return publishedCount;
    }
}
