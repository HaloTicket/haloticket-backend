package com.haloticket.event_service.organizer.entity;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Document("organizer_follows")
public record OrganizerFollow(@Id String id, String organizerId, String userId, Instant followedAt) {}
