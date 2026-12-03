package com.haloticket.event_service.blog.entity;

import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/** One outbound request, including failed and expired attempts. */
@Entity
@Table(name = "blog_risk_attempts", uniqueConstraints =
        @UniqueConstraint(name = "uk_blog_risk_attempt", columnNames = {"revision_id", "attempt_number"}))
@Getter
@Setter
public class BlogRiskAttempt {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "revision_id", nullable = false, updatable = false)
    private String revisionId;

    @Column(name = "attempt_number", nullable = false, updatable = false)
    private int attemptNumber;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private String requestedBy;

    @Column(name = "scan_input", nullable = false, updatable = false, columnDefinition = "TEXT")
    private String scanInput;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private RiskStatus status;

    @Column(name = "started_at", nullable = false, updatable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "result_json", columnDefinition = "TEXT")
    private String resultJson;

    @Column(name = "error_code", length = 64)
    private String errorCode;
}
