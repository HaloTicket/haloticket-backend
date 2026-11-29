package com.haloticket.event_service.organizer.authz;

import com.haloticket.event_service.organizer.model.OrganizerMemberRole;

import java.util.Set;

/** Quyền hiệu lực của một người dùng đối với một Ban tổ chức cụ thể. */
public record OrganizerAccess(
        String organizerId,
        String userId,
        boolean platformAdmin,
        OrganizerMemberRole role,
        String memberId,
        boolean inactive,
        Set<OrganizerPermission> permissions
) {
    public boolean has(OrganizerPermission permission) {
        return permissions != null && permissions.contains(permission);
    }
}
