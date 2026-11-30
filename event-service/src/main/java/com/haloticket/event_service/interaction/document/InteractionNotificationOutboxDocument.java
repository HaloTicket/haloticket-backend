package com.haloticket.event_service.interaction.document;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Hộp thư đi thông báo Interaction gửi sang Kafka (collection {@code interaction_notification_outbox}). */
@Document("interaction_notification_outbox")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InteractionNotificationOutboxDocument {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PUBLISHED = "PUBLISHED";

    @Id
    private String id;

    private String eventKey;
    private String eventType;
    private String recipientUserId;
    private String aggregateId;
    private String payload;
    private String status;
    private int retryCount;
    private Instant nextAttemptAt;
    private Instant leaseUntil;
    private String leaseToken;
    private Instant createdAt;
    private Instant publishedAt;
}
