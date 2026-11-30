package com.haloticket.event_service.member.service;

import com.haloticket.event_service.member.dto.EventMemberInviteRequest;
import com.haloticket.event_service.member.dto.EventMemberResponse;
import com.haloticket.event_service.member.dto.MemberInvitationAcceptResponse;
import com.haloticket.event_service.member.dto.MemberInvitationPreviewResponse;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.authz.EventAccess;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/** Cài đặt nghiệp vụ thành viên của sự kiện trên bảng {@code StaffAssignment}: quản lý danh sách, vai trò, trạng thái và điều phối luồng lời mời. */
@Service
@RequiredArgsConstructor
public class EventMemberServiceImpl implements EventMemberService {

    private final StaffAssignmentRepository staffAssignmentRepository;
    private final UserInternalServiceClient userInternalServiceClient;
    private final MemberAccessSupport accessSupport;
    private final MemberInvitationService invitationService;
    private final EventRepository events;
    private final OrganizerMemberRepository organizerMembers;

    /** Liệt kê thành viên và lời mời của sự kiện. Với mỗi người đã có tài khoản, thử lấy tên, email, ảnh từ user-service; lỗi gọi dịch vụ thì dùng dữ liệu đã lưu. Chỉ OWNER, ADMIN, MANAGER được xem. */
    @Override
    @Transactional(readOnly = true)
    public List<EventMemberResponse> getEventMembers(String eventId, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        // cho phép OWNER, ADMIN, MANAGER xem danh sách thành viên
        accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN, StaffRole.MANAGER);

        List<StaffAssignment> assignments = staffAssignmentRepository.findByEventId(eventId);
        List<EventMemberResponse> members = assignments.stream().map(a -> {
            String avatarUrl = null;
            String name = a.getName();
            String email = a.getEmail();
            if (a.getUserId() != null) {
                try {
                    InternalUserResponse userResp = userInternalServiceClient.getUserById(a.getUserId());
                    if (userResp != null) {
                        if (userResp.getAvatarUrl() != null) avatarUrl = userResp.getAvatarUrl();
                        if (userResp.getFullName() != null) name = userResp.getFullName();
                        if (userResp.getEmail() != null) email = userResp.getEmail();
                    }
                } catch (Exception ex) {
                    // bỏ qua, dùng lại thông tin đã lưu trong phân công
                }
            }
            return EventMemberResponse.builder()
                    .id(a.getId())
                    .userId(a.getStatus() == StaffAssignmentStatus.ACTIVE ? a.getUserId() : null)
                    .name(name)
                    .email(email)
                    .avatar(avatarUrl)
                    .role(a.getRole())
                    .status(a.statusLabel())
                    .addedAt(a.getAssignedAt())
                    .invitationExpiresAt(a.getStatus() == StaffAssignmentStatus.PENDING ? a.getInvitationExpiresAt() : null)
                    .build();
        }).collect(Collectors.toCollection(ArrayList::new));
        events.findById(eventId).map(event -> event.getPrimaryOrganizerId()).ifPresent(orgId -> {
            for (var member : organizerMembers.findByOrganizerIdOrderByCreatedAtAsc(orgId)) {
                if (member.getMembershipStatus() != OrganizerMembershipStatus.ACTIVE
                        || (member.getRole().name().equals("STAFF"))
                        || assignments.stream().anyMatch(a -> a.getUserId().equals(member.getUserId())
                            && a.getStatus() == StaffAssignmentStatus.ACTIVE)) continue;
                String name = null;
                String email = null;
                try {
                    InternalUserResponse person = userInternalServiceClient.getUserById(member.getUserId());
                    if (person != null) {
                        name = person.getFullName();
                        email = person.getEmail();
                    }
                } catch (RuntimeException unavailable) {
                    // Preserve the inherited entitlement even when the directory is temporarily unavailable.
                }
                members.add(EventMemberResponse.builder().id("inherited-" + member.getId())
                        .name(name).email(email).role(StaffRole.valueOf(member.getRole().name()))
                        .status("INHERITED").addedAt(member.getJoinedAt()).build());
            }
        });
        return members;
    }

    @Override
    public EventMemberResponse inviteMember(String eventId, EventMemberInviteRequest request, String authorization) {
        return invitationService.inviteMember(eventId, request, authorization);
    }

    @Override
    public EventMemberResponse resendInvitation(String eventId, String assignmentId, String authorization) {
        return invitationService.resendInvitation(eventId, assignmentId, authorization);
    }

    @Override
    public MemberInvitationPreviewResponse previewInvitation(String token, String authorization) {
        return invitationService.previewInvitation(token, authorization);
    }

    @Override
    public MemberInvitationAcceptResponse acceptInvitation(String token, String authorization) {
        return invitationService.acceptInvitation(token, authorization);
    }

    @Override
    public void declineInvitation(String token, String authorization) {
        invitationService.declineInvitation(token, authorization);
    }

    /**
     * Đổi vai trò của thành viên. Chỉ OWNER hoặc ADMIN được gọi; chỉ OWNER được sửa vai trò của chủ sự kiện hoặc gán OWNER, và người được gán OWNER phải đang {@code ACTIVE}.
     * @param eventId id sự kiện
     * @param assignmentId id phân công cần đổi
     * @param newRole vai trò mới
     * @param authorization header Authorization của người gọi
     * @return thành viên sau khi đổi vai trò
     * @throws ResponseStatusException 403 {@code CANNOT_MODIFY_OWNER} hoặc {@code CANNOT_ASSIGN_OWNER}, 404 {@code MEMBER_NOT_FOUND}, 400 {@code MEMBER_NOT_ACTIVE}
     */
    @Override
    public EventMemberResponse changeMemberRole(String eventId, String assignmentId, StaffRole newRole, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        StaffRole currentRole = accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN);

        StaffAssignment assignment = staffAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
        accessSupport.requireAssignmentOfEvent(assignment, eventId);

        if (assignment.getOrganizerScopeId() != null && (newRole == StaffRole.OWNER || newRole == StaffRole.ADMIN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "INVALID_EVENT_ASSIGNMENT_ROLE");
        }
        if (assignment.getRole() == StaffRole.OWNER && currentRole != StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CANNOT_MODIFY_OWNER");
        }
        if (newRole == StaffRole.OWNER && currentRole != StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CANNOT_ASSIGN_OWNER");
        }
        if (newRole == StaffRole.OWNER && assignment.getStatus() != StaffAssignmentStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "MEMBER_NOT_ACTIVE");
        }

        assignment.setRole(newRole);
        assignment = staffAssignmentRepository.save(assignment);

        return EventMemberResponse.builder()
                .id(assignment.getId())
                .name(assignment.getName())
                .email(assignment.getEmail())
                .role(assignment.getRole())
                .status(assignment.getStatus().name())
                .addedAt(assignment.getAssignedAt())
                .build();
    }

    /**
     * Khóa ({@code REVOKED}) hoặc mở lại ({@code ACTIVE}) một thành viên. Lời mời chưa trả lời không đổi được ở đây (người nhận tự trả lời, hoặc hủy bằng cách xóa). Chủ sự kiện chỉ bị sửa bởi chính OWNER.
     * @param eventId id sự kiện
     * @param assignmentId id phân công cần đổi
     * @param newStatus trạng thái mới, không phân biệt hoa thường
     * @param authorization header Authorization của người gọi
     * @return thành viên sau khi đổi trạng thái
     * @throws ResponseStatusException 400 {@code INVALID_STATUS} hoặc {@code INVALID_STATUS_TRANSITION}, 403 {@code CANNOT_MODIFY_OWNER}, 404 {@code MEMBER_NOT_FOUND}
     */
    @Override
    public EventMemberResponse changeMemberStatus(String eventId, String assignmentId, String newStatus, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        StaffRole currentRole = accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN);

        StaffAssignment assignment = staffAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
        accessSupport.requireAssignmentOfEvent(assignment, eventId);

        if (assignment.getRole() == StaffRole.OWNER && currentRole != StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CANNOT_MODIFY_OWNER");
        }

        StaffAssignmentStatus parsedStatus;
        try {
            parsedStatus = StaffAssignmentStatus.valueOf(newStatus == null ? "" : newStatus.trim().toUpperCase());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_STATUS");
        }
        // chỉ thành viên mới khóa và mở lại được; lời mời do người nhận trả lời (hoặc hủy bằng cách xóa)
        boolean toggle = parsedStatus == StaffAssignmentStatus.ACTIVE || parsedStatus == StaffAssignmentStatus.REVOKED;
        boolean isMember = assignment.getStatus() == StaffAssignmentStatus.ACTIVE || assignment.getStatus() == StaffAssignmentStatus.REVOKED;
        if (!toggle || !isMember) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, toggle ? "INVALID_STATUS_TRANSITION" : "INVALID_STATUS");
        }
        assignment.setStatus(parsedStatus);
        assignment.setRevokedAt(parsedStatus == StaffAssignmentStatus.REVOKED ? LocalDateTime.now() : null);
        assignment = staffAssignmentRepository.save(assignment);

        return EventMemberResponse.builder()
                .id(assignment.getId())
                .name(assignment.getName())
                .email(assignment.getEmail())
                .role(assignment.getRole())
                .status(assignment.getStatus().name())
                .addedAt(assignment.getAssignedAt())
                .build();
    }

    /**
     * Xóa thành viên hoặc hủy lời mời khỏi sự kiện. Chỉ OWNER mới xóa được chủ sự kiện.
     * @param eventId id sự kiện
     * @param assignmentId id phân công cần xóa
     * @param authorization header Authorization của người gọi
     * @throws ResponseStatusException 403 {@code CANNOT_MODIFY_OWNER}, 404 {@code MEMBER_NOT_FOUND}
     */
    @Override
    public void removeMember(String eventId, String assignmentId, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        StaffRole currentRole = accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN);

        StaffAssignment assignment = staffAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
        accessSupport.requireAssignmentOfEvent(assignment, eventId);

        if (assignment.getRole() == StaffRole.OWNER && currentRole != StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CANNOT_MODIFY_OWNER");
        }

        staffAssignmentRepository.delete(assignment);
    }

    /**
     * Chuyển quyền chủ sự kiện cho một thành viên đang hoạt động; chủ cũ được hạ xuống ADMIN. Chỉ OWNER hiện tại được gọi.
     * @param eventId id sự kiện
     * @param assignmentId id phân công của người nhận quyền
     * @param authorization header Authorization của chủ sự kiện
     * @throws ResponseStatusException 400 {@code INVALID_ASSIGNMENT}, {@code ALREADY_OWNER} hoặc {@code MEMBER_NOT_ACTIVE}, 404 {@code ASSIGNMENT_NOT_FOUND}
     */
    @Override
    public void transferOwner(String eventId, String assignmentId, String authorization) {
        Event event = events.findById(eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        if (event.getPrimaryOrganizerId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_OWNERSHIP_INHERITED");
        }
        String uid = accessSupport.userIdFromAuth(authorization);
        accessSupport.requireRole(eventId, uid, StaffRole.OWNER);

        StaffAssignment targetAssignment = staffAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ASSIGNMENT_NOT_FOUND"));

        if (!targetAssignment.getEvent().getId().equals(eventId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ASSIGNMENT");
        }

        if (targetAssignment.getRole() == StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ALREADY_OWNER");
        }
        if (targetAssignment.getStatus() != StaffAssignmentStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "MEMBER_NOT_ACTIVE");
        }

        // đổi vai trò của phân công được chọn thành OWNER
        targetAssignment.setRole(StaffRole.OWNER);
        staffAssignmentRepository.save(targetAssignment);

        // chủ cũ không bị xóa mà bị hạ xuống ADMIN
        Optional<StaffAssignment> currentOwnerAssignment = staffAssignmentRepository.findByEventId(eventId).stream()
                .filter(a -> a.getUserId().equals(uid)).findFirst();

        if (currentOwnerAssignment.isPresent()) {
            currentOwnerAssignment.get().setRole(StaffRole.ADMIN);
            staffAssignmentRepository.save(currentOwnerAssignment.get());
        }
    }

    /**
     * Trả về vai trò của người gọi trong sự kiện.
     * @throws ResponseStatusException 403 {@code NOT_IN_EVENT} khi người gọi không thuộc sự kiện
     */
    @Override
    public StaffRole getMyRole(String eventId, String authorization) {
        EventAccess access = accessSupport.accessOf(eventId, accessSupport.userIdFromAuth(authorization));
        if (access.role() == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "NOT_IN_EVENT");
        }
        return access.role();
    }

    /** Trả về vai trò và tập quyền của người gọi trên sự kiện. */
    @Override
    public EventAccess getMyAccess(String eventId, String authorization) {
        return accessSupport.accessOf(eventId, accessSupport.userIdFromAuth(authorization));
    }
}
