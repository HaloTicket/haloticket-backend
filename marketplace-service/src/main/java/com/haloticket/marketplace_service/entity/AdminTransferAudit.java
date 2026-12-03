package com.haloticket.marketplace_service.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "marketplace_admin_transfer_audit", indexes = @Index(
        name = "idx_marketplace_admin_transfer_audit_target", columnList = "target_type,target_id,recorded_at"))
@Getter @Builder @AllArgsConstructor @NoArgsConstructor
public class AdminTransferAudit {
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private String id;
    @Column(name = "target_type", nullable = false)
    private String targetType;
    @Column(name = "target_id", nullable = false)
    private String targetId;
    @Column(nullable = false)
    private String action;
    @Column(nullable = false, length = 1000)
    private String reason;
    @Column(name = "actor_id", nullable = false)
    private String actorId;
    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;
}
