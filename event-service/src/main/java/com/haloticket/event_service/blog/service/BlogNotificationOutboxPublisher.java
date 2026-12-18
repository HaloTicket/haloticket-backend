package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * Bộ phát hộp thư đi (outbox publisher) định kỳ đọc các bản ghi thông báo Blog đến hạn và gửi lên Kafka.
 * Thành công thì đánh dấu {@code PUBLISHED}; thất bại thì tăng số lần thử và lùi thời gian theo hàm mũ (tối đa 300 giây).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BlogNotificationOutboxPublisher {

    public static final String DEFAULT_TOPIC = "haloticket.blog.notification.v1";

    private final BlogNotificationOutboxRepository repository;
    private final KafkaTemplate<String, Object> kafka;
    private final ObjectMapper mapper;
    private final UserInternalServiceClient users;
    private final OrganizerAccessService organizers;

    @Value("${blog.notification.kafka-topic:" + DEFAULT_TOPIC + "}")
    private String topic = DEFAULT_TOPIC;

    @Value("${blog.notification.outbox-batch-size:50}")
    private int batchSize = 50;

    @Scheduled(fixedDelayString = "${blog.notification.outbox-poll-ms:1000}")
    @Transactional
    public int publishDue() {
        int publishedCount = 0;
        for (BlogNotificationOutbox item : repository.lockDue(Instant.now(), PageRequest.of(0, Math.max(1, batchSize)))) {
            try {
                if ("ORGANIZER_ROLE".equals(item.getDeliveryChannel())) {
                    String userId = item.getPostId();
                    if (!organizers.activeOrganizerIdsForUser(userId).isEmpty()) {
                        users.addRoleToUser(userId, "ORGANIZER");
                    }
                } else {
                    boolean direct = "DIRECT".equals(item.getDeliveryChannel());
                    // The Kafka producer serializes values as JSON. Sending a String would quote the entire object.
                    kafka.send(direct ? "haloticket.direct.notification.v1" : topic, item.getPostId(),
                            mapper.readTree(item.getPayload())).get(10, TimeUnit.SECONDS);
                }
                item.setStatus(BlogNotificationOutbox.STATUS_PUBLISHED);
                item.setPublishedAt(Instant.now());
                publishedCount++;
            } catch (Exception failure) {
                item.setRetryCount(item.getRetryCount() + 1);
                item.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300L, 1L << Math.min(8, item.getRetryCount()))));
                log.warn("Phát outbox thông báo Blog thất bại cho {} (lần thử {})", item.getEventKey(), item.getRetryCount(), failure);
            }
        }
        return publishedCount;
    }
}
