package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogRiskAttempt;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface BlogRiskAttemptRepository extends JpaRepository<BlogRiskAttempt, String> {
    Optional<BlogRiskAttempt> findByRevisionIdAndAttemptNumber(String revisionId, int attemptNumber);
}
