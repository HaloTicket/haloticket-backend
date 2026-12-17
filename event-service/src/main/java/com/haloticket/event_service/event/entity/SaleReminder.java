package com.haloticket.event_service.event.entity;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity
@Table(name="sale_reminders", indexes=@Index(name="idx_sale_due",columnList="check_at"))
@Getter @Setter @NoArgsConstructor
public class SaleReminder {
    @Id private String id;
    private String eventId;
    private String userId;
    private Instant opensAt;
    @Column(name="check_at", nullable=false) private Instant checkAt;
    private boolean warned;

    public SaleReminder(String eventId, String userId, Instant opensAt, Instant now) {
        this.id = eventId + ":" + userId;
        this.eventId = eventId;
        this.userId = userId;
        this.opensAt = opensAt;
        this.checkAt = now;
    }
}
