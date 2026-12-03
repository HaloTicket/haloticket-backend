package com.haloticket.event_service.organizer.entity;

import com.haloticket.event_service.event.model.EventOrganizerStatus;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "organizer_moderation_entries",
        indexes = @Index(name = "idx_organizer_moderation_history", columnList = "organizer_id,created_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class OrganizerModerationEntry {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "organizer_id", nullable = false, updatable = false)
    private String organizerId;

    @Column(nullable = false, updatable = false)
    private String actorId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private EventOrganizerStatus status;

    @Column(nullable = false, updatable = false, length = 2000)
    private String reason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}
