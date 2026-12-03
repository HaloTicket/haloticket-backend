package com.haloticket.marketplace_service.repository;

import com.haloticket.marketplace_service.entity.AdminTransferAudit;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AdminTransferAuditRepository extends JpaRepository<AdminTransferAudit, String> {
    List<AdminTransferAudit> findByTargetTypeAndTargetIdOrderByRecordedAtAsc(String type, String id);
    Optional<AdminTransferAudit> findFirstByTargetTypeAndTargetIdOrderByRecordedAtDesc(String type, String id);
    List<AdminTransferAudit> findByTargetTypeAndAction(String targetType, String action);
}
