package com.haloticket.event_service.organizer.repository;

import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Truy vấn thành viên của Ban tổ chức {@code OrganizerMember}. */
@Repository
public interface OrganizerMemberRepository extends JpaRepository<OrganizerMember, String> {

    Optional<OrganizerMember> findByOrganizerIdAndUserId(String organizerId, String userId);

    Optional<OrganizerMember> findByOrganizerIdAndInvitationId(String organizerId, String invitationId);

    List<OrganizerMember> findByOrganizerIdOrderByCreatedAtAsc(String organizerId);

    List<OrganizerMember> findByUserIdAndMembershipStatus(String userId, OrganizerMembershipStatus status);

    List<OrganizerMember> findByUserId(String userId);

    /** Kiểm tra bất kỳ lịch sử thành viên nào (kể cả đã thu hồi) để chống xung đột lợi ích khi đánh giá. */
    boolean existsByOrganizerIdAndUserId(String organizerId, String userId);

    long countByOrganizerIdAndMembershipStatus(String organizerId, OrganizerMembershipStatus status);

    long countByOrganizerIdAndRoleAndMembershipStatus(
            String organizerId, OrganizerMemberRole role, OrganizerMembershipStatus status);
}
