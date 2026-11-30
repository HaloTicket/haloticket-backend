package com.haloticket.event_service.organizer.dto;

import com.haloticket.event_service.blog.dto.BlogDtos;
import com.haloticket.event_service.event.dto.EventResponse;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Các DTO cho hồ sơ công khai Ban tổ chức, quản lý Ban tổ chức và thành viên. */
public final class OrganizerDtos {

    private OrganizerDtos() {}

    public record PublicProfile(
            String id,
            String slug,
            String name,
            String logo,
            String coverImage,
            String description,
            String contactInformation,
            String verificationStatus,
            String status,
            Integer joinedYear,
            Instant createdAt,
            long totalEvents,
            long upcomingEvents,
            long pastEvents,
            String profileKind
    ) {}

    public record DirectoryItem(String id, String slug, String name, String logo, String coverImage,
                                String verificationStatus, String profileKind) {}

    public record FollowState(boolean following) {}

    public record PublicEventsPage(
            List<EventResponse> items,
            int page,
            int pageSize,
            long totalItems,
            int totalPages
    ) {}

    public record PublicPostsPage(
            List<BlogDtos.PostSummary> items,
            int page,
            int pageSize,
            long totalItems,
            int totalPages
    ) {}

    public record MyOrganizationItem(
            String id,
            String slug,
            String name,
            String logo,
            String coverImage,
            String description,
            String contactInformation,
            String verificationStatus,
            String status,
            String role,
            Set<String> permissions,
            long manageableEventCount,
            Instant createdAt,
            String profileKind
    ) {}

    public record OrganizationCreateRequest(
            String name,
            String description,
            String logo,
            String coverImage,
            String contactInformation,
            String profileKind
    ) {}

    public record OrganizationUpdateRequest(
            String name,
            String description,
            String logo,
            String coverImage,
            String contactInformation,
            String profileKind
    ) {}

    public record MemberItem(
            String id,
            String organizerId,
            String userId,
            String name,
            String email,
            String role,
            String membershipStatus,
            String invitedBy,
            Instant joinedAt,
            Instant createdAt
    ) {}

    public record MemberAddRequest(
            String userId,
            String email,
            String name,
            String role,
            String message
    ) {}

    public record InvitationItem(String id, String organizerId, String organizerName, String email,
            String role, String invitedBy, Instant sentAt, Instant expiresAt, String status, String message) {}

    public record EventAssignmentItem(String eventId, String eventTitle, String role, boolean independent) {}
    public record EventAssignmentRequest(String role) {}

    public record MemberUpdateRequest(
            String role,
            String membershipStatus
    ) {}
}
