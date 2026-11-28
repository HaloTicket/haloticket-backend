package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogAuxiliary.ModerationLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
/** Append-only audit log. */
public interface BlogModerationLogRepository extends JpaRepository<ModerationLog, String> {
    List<ModerationLog> findByPostIdOrderByCreatedAtDesc(String postId);
}
