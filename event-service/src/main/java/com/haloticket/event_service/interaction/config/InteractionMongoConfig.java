package com.haloticket.event_service.interaction.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.mongodb.repository.config.EnableMongoRepositories;

/**
 * Tách riêng repository JPA (PostgreSQL) và MongoDB (Interaction Module) trong {@code event-service}
 * để Spring Data không quét nhầm entity/document giữa hai kho dữ liệu.
 */
@Configuration
@EnableJpaRepositories(basePackages = {
        "com.haloticket.event_service.analytics",
        "com.haloticket.event_service.blog",
        "com.haloticket.event_service.catalogconfig",
        "com.haloticket.event_service.event",
        "com.haloticket.event_service.member",
        "com.haloticket.event_service.organizer",
        "com.haloticket.event_service.transfer",
        "com.haloticket.event_service.venue",
        "com.haloticket.event_service.voucher"
})
@EnableMongoRepositories(basePackages = "com.haloticket.event_service.interaction.repository")
public class InteractionMongoConfig {
}
