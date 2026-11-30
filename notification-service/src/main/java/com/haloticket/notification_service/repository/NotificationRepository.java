package com.haloticket.notification_service.repository;

import com.haloticket.notification_service.entity.Notification;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;

import java.util.Optional;

public interface NotificationRepository extends MongoRepository<Notification, String> {
    Optional<Notification> findByEventId(String eventId);

    @Query("{ 'aggregatedEventIds': ?0 }")
    Optional<Notification> findByAggregatedEventIdsContaining(String eventId);
}
