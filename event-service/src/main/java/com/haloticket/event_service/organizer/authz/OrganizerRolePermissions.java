package com.haloticket.event_service.organizer.authz;

import com.haloticket.event_service.organizer.model.OrganizerMemberRole;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.haloticket.event_service.organizer.authz.OrganizerPermission.*;

/** Ánh xạ vai trò thành viên Ban tổ chức sang tập quyền tương ứng. */
public final class OrganizerRolePermissions {

    private static final Map<OrganizerMemberRole, Set<OrganizerPermission>> TABLE = new EnumMap<>(OrganizerMemberRole.class);

    static {
        TABLE.put(OrganizerMemberRole.OWNER, EnumSet.allOf(OrganizerPermission.class));
        TABLE.put(OrganizerMemberRole.ADMIN, EnumSet.allOf(OrganizerPermission.class));
        TABLE.put(OrganizerMemberRole.MANAGER, EnumSet.of(
                ORGANIZER_READ,
                REVIEW_READ,
                REVIEW_REPLY,
                REVIEW_REPLY_UPDATE,
                REVIEW_REPORT,
                QUESTION_READ,
                QUESTION_REPLY
        ));
        TABLE.put(OrganizerMemberRole.STAFF, EnumSet.of(
                ORGANIZER_READ,
                REVIEW_READ,
                QUESTION_READ
        ));
    }

    private OrganizerRolePermissions() {}

    public static Set<OrganizerPermission> of(OrganizerMemberRole role) {
        return role == null ? Set.of() : Set.copyOf(TABLE.getOrDefault(role, Set.of()));
    }

    public static Set<OrganizerPermission> all() {
        return EnumSet.allOf(OrganizerPermission.class);
    }
}
