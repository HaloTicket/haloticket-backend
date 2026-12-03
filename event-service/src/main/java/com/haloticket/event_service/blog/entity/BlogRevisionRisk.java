package com.haloticket.event_service.blog.entity;

import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/** Current queue state and the last usable assessment for one submitted revision. */
@Entity
@Table(name = "blog_revision_risks", indexes = {
        @Index(name = "idx_blog_risk_due", columnList = "status,due_at"),
        @Index(name = "idx_blog_risk_level_score", columnList = "risk_level,risk_score")
})
@Getter
@Setter
public class BlogRevisionRisk {
    @Id
    @Column(name = "revision_id")
    private String revisionId;

    @Column(name = "post_id", nullable = false, updatable = false)
    private String postId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private RiskStatus status;

    /** The enqueue time for QUEUED, or the lease expiration for RUNNING. */
    @Column(name = "due_at")
    private Instant dueAt;

    @Column(name = "requested_by", nullable = false)
    private String requestedBy;

    @Column(name = "scan_input", nullable = false, columnDefinition = "TEXT")
    private String scanInput;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Column(name = "attempts_in_run", nullable = false)
    private int attemptsInRun;

    @Column(name = "assessment_attempt")
    private Integer assessmentAttempt;

    @Enumerated(EnumType.STRING)
    @Column(name = "risk_level", length = 16)
    private RiskLevel riskLevel;

    @Column(name = "risk_score")
    private Integer riskScore;

    private Boolean complete;

    @Column(name = "assessed_at")
    private Instant assessedAt;

    @Column(name = "ruleset_version", length = 100)
    private String rulesetVersion;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(name = "high_notified", nullable = false)
    private boolean highNotified;
}
