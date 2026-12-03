package com.haloticket.event_service.organizer.authz;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.authz.RolePermissions;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Kiểm tra quyền cấp Ban tổ chức độc lập với quyền cấp sự kiện.
 * Thành viên chỉ được cấp quyền ở một sự kiện không mặc nhiên có quyền trên Ban tổ chức hoặc sự kiện khác.
 */
@Service
@RequiredArgsConstructor
public class OrganizerAccessService {

    private final EventOrganizerRepository organizerRepository;
    private final OrganizerMemberRepository memberRepository;
    private final StaffAssignmentRepository staffAssignmentRepository;
    private final EventRepository eventRepository;
    private final CallerIds callers;

    /** Tính quyền của người dùng đối với một Ban tổ chức. */
    @Transactional(readOnly = true)
    public OrganizerAccess forUser(String userId, String organizerId, boolean platformAdmin) {
        EventOrganizer organizer = organizerRepository.findById(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        if (platformAdmin) {
            return new OrganizerAccess(organizerId, userId, true, null, null, false, operationalPermissions(organizer, OrganizerRolePermissions.all()));
        }
        if (userId == null || userId.isBlank()) {
            return new OrganizerAccess(organizerId, userId, false, null, null, false, Set.of());
        }
        Optional<OrganizerMember> memberOpt = memberRepository.findByOrganizerIdAndUserId(organizerId, userId);
        if (memberOpt.isEmpty()) {
            return new OrganizerAccess(organizerId, userId, false, null, null, false, Set.of());
        }
        OrganizerMember member = memberOpt.get();
        if (organizer.getStatus() == EventOrganizerStatus.REVOKED
                || member.getMembershipStatus() != OrganizerMembershipStatus.ACTIVE) {
            return new OrganizerAccess(organizerId, userId, false, null, member.getId(), true, Set.of());
        }
        return new OrganizerAccess(
                organizerId,
                userId,
                false,
                member.getRole(),
                member.getId(),
                false,
                operationalPermissions(organizer, OrganizerRolePermissions.of(member.getRole()))
        );
    }

    /** Bắt buộc người gọi có quyền {@code permission} trên Ban tổ chức. */
    @Transactional(readOnly = true)
    public OrganizerAccess require(String organizerId, OrganizerPermission permission, String authorization) {
        String userId = callers.userId(authorization);
        OrganizerAccess access = forUser(userId, organizerId, EventAccessService.isPlatformAdmin());
        if (!access.has(permission)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }
        return access;
    }

    /** Danh sách ID các Ban tổ chức đang hoạt động mà người dùng có membership ACTIVE. */
    @Transactional(readOnly = true)
    public List<String> activeOrganizerIdsForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        List<OrganizerMember> activeMembers = memberRepository.findByUserIdAndMembershipStatus(
                userId, OrganizerMembershipStatus.ACTIVE);
        if (activeMembers.isEmpty()) {
            return List.of();
        }
        Set<String> candidateOrgIds = activeMembers.stream()
                .map(OrganizerMember::getOrganizerId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, EventOrganizer> orgsById = organizerRepository.findByIdIn(candidateOrgIds).stream()
                .collect(Collectors.toMap(EventOrganizer::getId, o -> o));
        return activeMembers.stream()
                .map(OrganizerMember::getOrganizerId)
                .filter(orgId -> {
                    EventOrganizer org = orgsById.get(orgId);
                    return org != null && org.getStatus() != EventOrganizerStatus.REVOKED;
                })
                .distinct()
                .toList();
    }

    @Transactional(readOnly = true)
    public Set<String> permittedOrganizerIds(String userId, OrganizerPermission permission) {
        return activeOrganizerIdsForUser(userId).stream()
                .filter(id -> forUser(userId, id, false).has(permission))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Hợp các eventId người dùng có quyền tương tác thông qua:
     * (1) StaffAssignment ACTIVE mang {@code eventPermission}, hoặc
     * (2) OrganizerMember ACTIVE mang {@code orgPermission} trên Ban tổ chức sở hữu sự kiện.
     */
    @Transactional(readOnly = true)
    public Set<String> accessibleEventIdsForInteraction(
            String userId, Permission eventPermission, OrganizerPermission orgPermission) {
        if (userId == null || userId.isBlank()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();

        List<StaffAssignment> activeAssignments = staffAssignmentRepository.findByUserIdAndStatus(
                userId, StaffAssignmentStatus.ACTIVE);
        for (StaffAssignment sa : activeAssignments) {
            if (validAssignment(userId, sa, sa.getEvent(), eventPermission)) {
                result.add(sa.getEvent().getId());
            }
        }

        List<OrganizerMember> activeMembers = memberRepository.findByUserIdAndMembershipStatus(
                userId, OrganizerMembershipStatus.ACTIVE);
        Set<String> permittedOrgIds = activeMembers.stream()
                .filter(m -> OrganizerRolePermissions.of(m.getRole()).contains(orgPermission))
                .map(OrganizerMember::getOrganizerId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!permittedOrgIds.isEmpty()) {
            Set<String> activeOrgIds = organizerRepository.findByIdIn(permittedOrgIds).stream()
                    .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                    .map(EventOrganizer::getId)
                    .collect(Collectors.toSet());
            if (!activeOrgIds.isEmpty()) {
                result.addAll(eventRepository.findEventIdsByOrganizerIds(activeOrgIds));
            }
        }
        return result;
    }

    /** Kiểm tra người dùng có quyền tương tác với một sự kiện cụ thể theo quyền sự kiện hoặc quyền Ban tổ chức. */
    @Transactional(readOnly = true)
    public boolean canAccessEventInteraction(
            String userId, Event event, Permission eventPermission, OrganizerPermission orgPermission, boolean platformAdmin) {
        if (platformAdmin) {
            return true;
        }
        if (userId == null || userId.isBlank() || event == null || event.getDraftDeletedAt() != null) {
            return false;
        }
        Optional<StaffAssignment> sa = staffAssignmentRepository.findByEventIdAndUserId(event.getId(), userId);
        if (sa.filter(assignment -> validAssignment(userId, assignment, event, eventPermission)).isPresent()) {
            return true;
        }
        String primaryOrgId = resolvePrimaryOrganizerId(event);
        if (primaryOrgId == null) {
            return false;
        }
        return forUser(userId, primaryOrgId, false).has(orgPermission);
    }

    /**
     * Kiểm tra xung đột lợi ích khi đánh giá sự kiện:
     * người tạo sự kiện, từng/đang là thành viên sự kiện, hoặc từng/đang là thành viên/chủ hồ sơ BTC của sự kiện.
     */
    @Transactional(readOnly = true)
    public boolean hasConflictOfInterest(String userId, Event event) {
        if (userId == null || userId.isBlank() || event == null) {
            return false;
        }
        if (userId.equals(event.getCreatedBy())) {
            return true;
        }
        if (staffAssignmentRepository.existsByEventIdAndUserId(event.getId(), userId)) {
            return true;
        }
        Set<String> orgIdsToCheck = new LinkedHashSet<>();
        if (event.getPrimaryOrganizerId() != null && !event.getPrimaryOrganizerId().isBlank()) {
            orgIdsToCheck.add(event.getPrimaryOrganizerId());
        }
        if (event.getOrganizers() != null) {
            for (EventOrganizer org : event.getOrganizers()) {
                if (org != null) {
                    if (userId.equals(org.getUserId())) {
                        return true;
                    }
                    if (org.getId() != null) {
                        orgIdsToCheck.add(org.getId());
                    }
                }
            }
        }
        if (!orgIdsToCheck.isEmpty()) {
            for (String orgId : orgIdsToCheck) {
                if (memberRepository.existsByOrganizerIdAndUserId(orgId, userId)) {
                    return true;
                }
            }
            for (EventOrganizer org : organizerRepository.findByIdIn(orgIdsToCheck)) {
                if (userId.equals(org.getUserId())) {
                    return true;
                }
            }
        }
        return false;
    }

    @Transactional(readOnly = true)
    public boolean isSuspended(String organizerId) {
        return organizerId != null && organizerRepository.findById(organizerId)
                .map(OrganizerOperationalStatus::suspended).orElse(false);
    }

    private static Set<OrganizerPermission> operationalPermissions(EventOrganizer organizer, Set<OrganizerPermission> permissions) {
        if (!OrganizerOperationalStatus.suspended(organizer)) return permissions;
        return permissions.stream().filter(p -> p == OrganizerPermission.ORGANIZER_READ
                || p == OrganizerPermission.REVIEW_READ || p == OrganizerPermission.QUESTION_READ).collect(Collectors.toUnmodifiableSet());
    }

    private boolean validAssignment(String userId, StaffAssignment assignment, Event event, Permission permission) {
        if (event == null || event.getDraftDeletedAt() != null
                || assignment.getStatus() != StaffAssignmentStatus.ACTIVE
                || !RolePermissions.of(assignment.getRole()).contains(permission)) return false;
        String scope = assignment.getOrganizerScopeId();
        return scope == null || (scope.equals(resolvePrimaryOrganizerId(event))
                && forUser(userId, scope, false).role() != null);
    }

    /** Xác định ID Ban tổ chức chính của sự kiện (ưu tiên {@code primaryOrganizerId}, dự phòng khi chỉ có đúng 1 liên kết). */
    public static String resolvePrimaryOrganizerId(Event event) {
        if (event == null) {
            return null;
        }
        if (event.getPrimaryOrganizerId() != null && !event.getPrimaryOrganizerId().isBlank()) {
            return event.getPrimaryOrganizerId();
        }
        if (event.getOrganizers() != null && event.getOrganizers().size() == 1 && event.getOrganizers().get(0) != null) {
            return event.getOrganizers().get(0).getId();
        }
        return null;
    }
}
