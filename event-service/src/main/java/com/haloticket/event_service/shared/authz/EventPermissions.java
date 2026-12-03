package com.haloticket.event_service.shared.authz;

import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Hàm duy nhất trả lời "người này được làm gì với sự kiện này", dựa trên staff_assignments, chỉ tính các dòng ACTIVE.
 * userId là id của user-service (cái staff_assignments lưu), không bao giờ là subject của Keycloak.
 */
@Service
public class EventPermissions {

    private final StaffAssignmentRepository assignments;
    private final EventRepository events;
    private final OrganizerAccessService organizers;

    @Autowired
    public EventPermissions(StaffAssignmentRepository assignments, EventRepository events, OrganizerAccessService organizers) {
        this.assignments = assignments;
        this.events = events;
        this.organizers = organizers;
    }

    EventPermissions(StaffAssignmentRepository assignments, EventRepository events) {
        this(assignments, events, null);
    }

    /**
     * Tính quyền của một người với một sự kiện. Admin nền tảng có đủ quyền (vai trò OWNER); người có dòng phân công ACTIVE nhận quyền theo vai trò;
     * phân công không còn ACTIVE hoặc không có phân công thì không có quyền nào.
     * @param userId id người dùng trong user-service, có thể null
     * @param eventId mã sự kiện
     * @param platformAdmin người gọi có ROLE_ADMIN hay không
     * @return quyền của người đó với sự kiện
     * @throws ResponseStatusException HTTP 404 {@code EVENT_NOT_FOUND} khi không có sự kiện
     */
    @Transactional(readOnly = true)
    public EventAccess forUser(String userId, String eventId, boolean platformAdmin) {
        Event event = events.findById(eventId).filter(candidate -> candidate.getDraftDeletedAt() == null)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        EventAccess access = resolve(userId, eventId, event, platformAdmin);
        if (access.permissions().isEmpty()) return access;
        var organizer = OrganizerOperationalStatus.primaryOrganizer(event);
        boolean suspended = organizer == null && organizers != null
                ? organizers.isSuspended(OrganizerAccessService.resolvePrimaryOrganizerId(event))
                : OrganizerOperationalStatus.suspended(organizer);
        if (!suspended) return access;
        var allowed = EnumSet.copyOf(access.permissions());
        allowed.removeAll(Set.of(Permission.EVENT_EDIT, Permission.POLICY_WRITE, Permission.VOUCHER_MANAGE,
                Permission.MEMBERS_MANAGE, Permission.OWNER_TRANSFER, Permission.BLOG_MANAGE));
        return new EventAccess(eventId, userId, access.platformAdmin(), access.role(), access.assignmentId(), access.inactive(), allowed);
    }

    private EventAccess resolve(String userId, String eventId, Event event, boolean platformAdmin) {
        if (platformAdmin) {
            return new EventAccess(eventId, userId, true, StaffRole.OWNER, null, false, RolePermissions.all());
        }
        if (Boolean.TRUE.equals(event.getRegisterNewOrganizer())) {
            return new EventAccess(eventId, userId, false, null, null, false,
                    userId != null && userId.equals(event.getCreatedBy()) ? Set.of(Permission.EVENT_EDIT) : Set.of());
        }
        String organizerId = organizers == null ? null : OrganizerAccessService.resolvePrimaryOrganizerId(event);
        var orgAccess = organizerId == null || userId == null ? null : organizers.forUser(userId, organizerId, false);
        StaffRole inherited = orgAccess == null || orgAccess.role() == null ? null : switch (orgAccess.role()) {
            case OWNER -> StaffRole.OWNER;
            case ADMIN -> StaffRole.ADMIN;
            case MANAGER -> StaffRole.MANAGER;
            case STAFF -> null;
        };
        Optional<StaffAssignment> row = userId == null ? Optional.empty() : assignments.findByEventIdAndUserId(eventId, userId);
        if (row.isPresent()) {
            StaffAssignment assignment = row.get();
            if (inherited != null && (assignment.getRole() == null || inherited.ordinal() <= assignment.getRole().ordinal())) {
                return new EventAccess(eventId, userId, false, inherited, null, false, RolePermissions.of(inherited));
            }
            if (assignment.getOrganizerScopeId() != null && (orgAccess == null || orgAccess.role() == null
                    || !assignment.getOrganizerScopeId().equals(organizerId))) {
                return new EventAccess(eventId, userId, false, null, assignment.getId(), true, Set.of());
            }
            if (assignment.getStatus() != StaffAssignmentStatus.ACTIVE) {
                if (inherited != null) return new EventAccess(eventId, userId, false, inherited, null, false, RolePermissions.of(inherited));
                return new EventAccess(eventId, userId, false, null, assignment.getId(), true, Set.of());
            }
            return new EventAccess(eventId, userId, false, assignment.getRole(), assignment.getId(), false,
                    RolePermissions.of(assignment.getRole()));
        }
        return new EventAccess(eventId, userId, false, inherited, null, false, RolePermissions.of(inherited));
    }
}
