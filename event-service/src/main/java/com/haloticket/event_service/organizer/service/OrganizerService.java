package com.haloticket.event_service.organizer.service;

import com.haloticket.event_service.blog.dto.BlogDtos;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.service.BlogAssembler;
import com.haloticket.event_service.event.dto.EventResponse;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.service.EventResponseMapper;
import com.haloticket.event_service.event.service.EventNotificationSupport;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.NotificationAdminDirectoryClient;
import com.haloticket.event_service.organizer.authz.OrganizerAccess;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.organizer.authz.OrganizerRolePermissions;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.*;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.model.OrganizerVerificationStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/** Nghiệp vụ hồ sơ công khai Ban tổ chức, quản lý nhiều Ban tổ chức và thành viên Ban tổ chức. */
@Service
@RequiredArgsConstructor
public class OrganizerService {

    private static final int MAX_PAGE_SIZE = 50;

    private final EventOrganizerRepository organizerRepository;
    private final OrganizerMemberRepository memberRepository;
    private final StaffAssignmentRepository assignmentRepository;
    private final EventRepository eventRepository;
    private final EventResponseMapper eventResponseMapper;
    private final OrganizerAccessService organizerAccessService;
    private final CallerIds callers;
    private final NotificationAdminDirectoryClient recipientDirectory;
    private final EventNotificationSupport notifications;
    private final UserInternalServiceClient userInternalServiceClient;
    private final BlogPostRepository blogPostRepository;
    private final BlogAssembler blogAssembler;

    @Transactional(readOnly = true)
    public List<DirectoryItem> getDirectory(int limit) {
        return organizerRepository.findPublicDirectory(PageRequest.of(0, Math.max(1, Math.min(100, limit)))).stream()
                .map(org -> new DirectoryItem(org.getId(), org.getSlug(), org.getName(), org.getAvatarUrl(),
                        org.getCoverImage(), verificationName(org), org.publicProfileKind()))
                .toList();
    }

    @Transactional(readOnly = true)
    public PublicProfile getPublicProfile(String idOrSlug) {
        EventOrganizer org = resolveActiveOrganizer(idOrSlug);
        List<Event> publicEvents = eventRepository.findPublicEventsByOrganizer(org.getId());
        LocalDateTime now = LocalDateTime.now();
        long totalEvents = publicEvents.size();
        long upcomingEvents = publicEvents.stream()
                .filter(e -> e.getEndTime() == null || e.getEndTime().isAfter(now))
                .count();
        long pastEvents = totalEvents - upcomingEvents;
        Integer joinedYear = org.getCreatedAt() != null ? org.getCreatedAt().getYear() : null;
        return new PublicProfile(
                org.getId(),
                org.getSlug(),
                org.getName(),
                org.getAvatarUrl(),
                org.getCoverImage(),
                org.getDescription(),
                org.getContactInformation(),
                verificationName(org),
                statusName(org),
                joinedYear,
                toUtc(org.getCreatedAt()),
                totalEvents,
                upcomingEvents,
                pastEvents,
                org.publicProfileKind()
        );
    }

    @Transactional(readOnly = true)
    public PublicEventsPage getPublicEvents(String idOrSlug, String scope, int page, int size) {
        EventOrganizer org = resolveActiveOrganizer(idOrSlug);
        int safePage = Math.max(0, page);
        int safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));

        LocalDateTime now = LocalDateTime.now();
        String normalizedScope = scope == null ? "all" : scope.trim().toLowerCase(Locale.ROOT);
        List<Event> filtered = eventRepository.findPublicEventsByOrganizer(org.getId()).stream()
                .filter(e -> switch (normalizedScope) {
                    case "upcoming" -> e.getEndTime() == null || e.getEndTime().isAfter(now);
                    case "past" -> e.getEndTime() != null && !e.getEndTime().isAfter(now);
                    default -> true;
                })
                .sorted(Comparator.comparing(Event::getStartTime, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Event::getId, Comparator.nullsLast(String::compareTo)))
                .toList();

        long totalItems = filtered.size();
        int totalPages = totalItems == 0 ? 0 : (int) Math.ceil((double) totalItems / safeSize);
        int fromIndex = safePage * safeSize;
        List<EventResponse> items = fromIndex >= filtered.size()
                ? List.of()
                : filtered.subList(fromIndex, Math.min(fromIndex + safeSize, filtered.size()))
                        .stream()
                        .map(eventResponseMapper::toEventSummary)
                        .toList();

        return new PublicEventsPage(items, safePage, safeSize, totalItems, totalPages);
    }

    @Transactional(readOnly = true)
    public PublicPostsPage getPublicPosts(String idOrSlug, int page, int size) {
        EventOrganizer org = resolveActiveOrganizer(idOrSlug);
        int safePage = Math.max(0, page);
        int safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));

        boolean isUnambiguousLegacyOwner = org.getUserId() != null && !org.getUserId().isBlank()
                && organizerRepository.findByUserIdOrderByCreatedAtDesc(org.getUserId()).stream()
                        .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                        .count() == 1L;

        PageRequest pageable = PageRequest.of(safePage, safeSize);
        Page<BlogPost> postPage = isUnambiguousLegacyOwner
                ? blogPostRepository.findPublishedForUnambiguousOrganizer(
                        PostStatus.PUBLISHED, org.getId(), org.getUserId(), pageable)
                : blogPostRepository.findByStatusAndOrganizerProfileIdAndDeletedAtIsNullAndPublishedRevisionIdIsNotNullOrderByPublishedAtDescIdDesc(
                        PostStatus.PUBLISHED, org.getId(), pageable);

        List<BlogDtos.PostSummary> items = blogAssembler.summaries(postPage.getContent());
        return new PublicPostsPage(items, safePage, safeSize, postPage.getTotalElements(), postPage.getTotalPages());
    }

    @Transactional(readOnly = true)
    public List<MyOrganizationItem> listMyOrganizations(String authorization) {
        String userId = callers.userId(authorization);
        List<OrganizerMember> memberships = memberRepository.findByUserIdAndMembershipStatus(
                userId, OrganizerMembershipStatus.ACTIVE);
        if (memberships.isEmpty()) {
            return List.of();
        }
        Set<String> orgIds = memberships.stream()
                .map(OrganizerMember::getOrganizerId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, EventOrganizer> orgsById = organizerRepository.findByIdIn(orgIds).stream()
                .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                .collect(Collectors.toMap(EventOrganizer::getId, o -> o));

        return memberships.stream()
                .filter(m -> orgsById.containsKey(m.getOrganizerId()))
                .map(m -> {
                    EventOrganizer org = orgsById.get(m.getOrganizerId());
                    Set<String> permissions = OrganizerRolePermissions.of(m.getRole()).stream()
                            .map(Enum::name)
                            .collect(Collectors.toCollection(LinkedHashSet::new));
                    return toMyOrganizationItem(org, userId, m.getRole().name(), permissions);
                })
                .sorted(Comparator.comparing(MyOrganizationItem::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    @Transactional(readOnly = true)
    public MyOrganizationItem getOrganizationDetail(String organizerId, String authorization) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_READ, authorization);
        EventOrganizer org = organizerRepository.findById(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        String role = access.role() != null ? access.role().name() : (access.platformAdmin() ? "PLATFORM_ADMIN" : null);
        Set<String> perms = access.permissions().stream().map(Enum::name).collect(Collectors.toCollection(LinkedHashSet::new));
        return toMyOrganizationItem(org, access.userId(), role, perms);
    }

    @Transactional
    public MyOrganizationItem updateOrganization(String organizerId, String authorization, OrganizationUpdateRequest request) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_UPDATE, authorization);
        EventOrganizer org = organizerRepository.findById(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        if (request != null) {
            if (request.name() != null) {
                if (!request.name().strip().equals(org.getName())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_IDENTITY_REVIEW_REQUIRED");
                }
            }
            if (request.description() != null) {
                org.setDescription(trimToNull(request.description()));
            }
            if (request.logo() != null) {
                org.setAvatarUrl(trimToNull(request.logo()));
            }
            if (request.coverImage() != null) {
                org.setCoverImage(trimToNull(request.coverImage()));
            }
            if (request.contactInformation() != null) {
                org.setContactInformation(trimToNull(request.contactInformation()));
            }
            if (request.profileKind() != null && !profileKind(request.profileKind()).equals(org.publicProfileKind())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_IDENTITY_REVIEW_REQUIRED");
            }
        }
        org = organizerRepository.save(org);
        String role = access.role() != null ? access.role().name() : (access.platformAdmin() ? "PLATFORM_ADMIN" : null);
        Set<String> perms = access.permissions().stream().map(Enum::name).collect(Collectors.toCollection(LinkedHashSet::new));
        return toMyOrganizationItem(org, access.userId(), role, perms);
    }

    @Transactional(readOnly = true)
    public List<MemberItem> listMembers(String organizerId, String authorization) {
        organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        List<OrganizerMember> members = memberRepository.findByOrganizerIdOrderByCreatedAtAsc(organizerId);
        return members.stream().filter(member -> member.getMembershipStatus() != OrganizerMembershipStatus.INVITED
                && (member.getInvitationSentAt() == null || member.getJoinedAt() != null))
                .map(this::toMemberItem).toList();
    }

    @Transactional
    public InvitationItem addMember(String organizerId, String authorization, MemberAddRequest request) {
        EventOrganizer organizer = lockOrganization(organizerId);
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        String email = request == null || request.email() == null ? "" : request.email().strip().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !email.matches("[^@\\s]+@[^@\\s]+[.][^@\\s]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ORGANIZER_INVITATION_EMAIL_INVALID");
        }
        OrganizerMemberRole role = parseRole(request.role(), OrganizerMemberRole.STAFF);
        if (role == OrganizerMemberRole.OWNER || (!access.platformAdmin() && access.role() != OrganizerMemberRole.OWNER
                && role != OrganizerMemberRole.STAFF && role != OrganizerMemberRole.MANAGER)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }
        String userId;
        try {
            userId = recipientDirectory.resolve(email).userId();
        } catch (FeignException.NotFound missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_INVITEE_MUST_REGISTER");
        }
        OrganizerMember member = memberRepository.findByOrganizerIdAndUserId(organizerId, userId)
                .orElseGet(() -> OrganizerMember.builder().organizerId(organizerId).userId(userId).build());
        if (member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE || "PENDING".equals(invitationStatus(member))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_MEMBER_ALREADY_EXISTS");
        }
        member.setRole(role);
        member.setInvitationEmail(email);
        member.setInvitationMessage(request.message() == null || request.message().length() > 500 ? null : request.message().strip());
        member.setInvitedBy(access.userId());
        sendInvitation(organizer, member);
        return toInvitation(organizer, member);
    }

    @Transactional(readOnly = true)
    public List<InvitationItem> listInvitations(String organizerId, String authorization) {
        organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        EventOrganizer organizer = resolveActiveOrganizer(organizerId);
        return memberRepository.findByOrganizerIdOrderByCreatedAtAsc(organizerId).stream()
                .filter(member -> member.getInvitationId() != null)
                .map(member -> toInvitation(organizer, member)).toList();
    }

    @Transactional(readOnly = true)
    public InvitationItem viewInvitation(String organizerId, String inviteId, String authorization) {
        EventOrganizer organizer = resolveActiveOrganizer(organizerId);
        return toInvitation(organizer, requireRecipient(organizerId, inviteId, authorization));
    }

    @Transactional
    public InvitationItem respondToInvitation(String organizerId, String inviteId, String authorization, boolean accept) {
        EventOrganizer organizer = lockOrganization(organizerId);
        OrganizerMember member = requireRecipient(organizerId, inviteId, authorization);
        String result = accept ? "ACCEPTED" : "DECLINED";
        if (result.equals(invitationStatus(member))) return toInvitation(organizer, member);
        if (!"PENDING".equals(invitationStatus(member))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_INVITATION_NOT_PENDING");
        }
        member.setInvitationStatus(result);
        member.setMembershipStatus(accept ? OrganizerMembershipStatus.ACTIVE : OrganizerMembershipStatus.REVOKED);
        member.setJoinedAt(accept ? LocalDateTime.now() : null);
        memberRepository.save(member);
        if (accept) notifications.enqueueOrganizerRoleGrant(member.getUserId());
        notifyMember(member.getInvitedBy(), "ORGANIZER_INVITATION_" + result,
                accept ? "Lời mời được chấp nhận" : "Lời mời bị từ chối",
                member.getInvitationEmail() + (accept ? " đã tham gia " : " đã từ chối tham gia ") + organizer.getName() + ".",
                "/organizer/organizations/" + organizerId + "/members");
        return toInvitation(organizer, member);
    }

    @Transactional
    public InvitationItem manageInvitation(String organizerId, String inviteId, String authorization, boolean resend) {
        EventOrganizer organizer = lockOrganization(organizerId);
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = requireInvitation(organizerId, inviteId);
        requireMemberManager(access, member);
        String status = invitationStatus(member);
        if (resend && ("PENDING".equals(status) || "EXPIRED".equals(status))) {
            if ("PENDING".equals(status) && member.getInvitationSentAt().isAfter(LocalDateTime.now().minusMinutes(5))) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "ORGANIZER_INVITATION_RESEND_LIMIT");
            }
            member.setInvitedBy(access.userId());
            sendInvitation(organizer, member);
        } else if (!resend && "PENDING".equals(status)) {
            member.setInvitationStatus("CANCELLED");
            member.setMembershipStatus(OrganizerMembershipStatus.REVOKED);
            memberRepository.save(member);
        } else {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_INVITATION_NOT_PENDING");
        }
        return toInvitation(organizer, member);
    }

    private EventOrganizer lockOrganization(String organizerId) {
        EventOrganizer organizer = organizerRepository.findByIdForUpdate(organizerId)
                .filter(org -> org.getStatus() != EventOrganizerStatus.REVOKED)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        OrganizerOperationalStatus.requireOperational(organizer);
        return organizer;
    }

    private OrganizerMember requireInvitation(String organizerId, String inviteId) {
        return memberRepository.findByOrganizerIdAndInvitationId(organizerId, inviteId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_INVITATION_NOT_FOUND"));
    }

    private OrganizerMember requireRecipient(String organizerId, String inviteId, String authorization) {
        OrganizerMember member = requireInvitation(organizerId, inviteId);
        if (!member.getUserId().equals(callers.userId(authorization))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_INVITATION_NOT_FOUND");
        }
        return member;
    }

    private void sendInvitation(EventOrganizer organizer, OrganizerMember member) {
        LocalDateTime now = LocalDateTime.now();
        member.setInvitationId(UUID.randomUUID().toString());
        member.setInvitationSentAt(now);
        member.setInvitationExpiresAt(now.plusDays(7));
        member.setInvitationStatus("PENDING");
        member.setMembershipStatus(OrganizerMembershipStatus.INVITED);
        memberRepository.save(member);
        notifyMember(member.getUserId(), "ORGANIZER_INVITATION_RECEIVED", "Bạn có lời mời tham gia Ban tổ chức",
                "Bạn được mời tham gia " + organizer.getName() + " với vai trò " + member.getRole() + ".",
                "/organizer/organizations/" + organizer.getId() + "/invitations/" + member.getInvitationId());
    }

    private static String invitationStatus(OrganizerMember member) {
        if ("PENDING".equals(member.getInvitationStatus()) && member.getInvitationExpiresAt() != null
                && !member.getInvitationExpiresAt().isAfter(LocalDateTime.now())) return "EXPIRED";
        return member.getInvitationStatus();
    }

    private InvitationItem toInvitation(EventOrganizer organizer, OrganizerMember member) {
        return new InvitationItem(member.getInvitationId(), organizer.getId(), organizer.getName(), member.getInvitationEmail(),
                member.getRole().name(), member.getInvitedBy(), toUtc(member.getInvitationSentAt()),
                toUtc(member.getInvitationExpiresAt()), invitationStatus(member), member.getInvitationMessage());
    }

    private void notifyMember(String recipient, String type, String title, String message, String url) {
        notifications.publish(recipient, type, title, message, Map.of("targetUrl", url, "deepLink", url));
    }

    private static void requireMemberManager(OrganizerAccess access, OrganizerMember member) {
        if (!access.platformAdmin() && access.role() != OrganizerMemberRole.OWNER
                && (member.getRole() == OrganizerMemberRole.OWNER || member.getRole() == OrganizerMemberRole.ADMIN
                    || member.getUserId().equals(access.userId()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }
    }

    @Transactional
    public MemberItem updateMember(String organizerId, String memberId, String authorization, MemberUpdateRequest request) {
        lockOrganization(organizerId);
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = memberRepository.findById(memberId)
                .filter(m -> organizerId.equals(m.getOrganizerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_MEMBER_NOT_FOUND"));

        requireMemberManager(access, member);
        if (member.getMembershipStatus() == OrganizerMembershipStatus.INVITED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_INVITATION_NOT_ACCEPTED");
        }
        if (request == null) {
            return toMemberItem(member);
        }

        OrganizerMemberRole nextRole = request.role() != null && !request.role().isBlank()
                ? parseRole(request.role(), null)
                : member.getRole();
        OrganizerMembershipStatus nextStatus = request.membershipStatus() != null && !request.membershipStatus().isBlank()
                ? parseStatus(request.membershipStatus())
                : member.getMembershipStatus();

        if ((!access.platformAdmin() && access.role() != OrganizerMemberRole.OWNER
                && (nextRole == OrganizerMemberRole.OWNER || nextRole == OrganizerMemberRole.ADMIN))
                || (nextStatus == OrganizerMembershipStatus.ACTIVE && member.getMembershipStatus() == OrganizerMembershipStatus.REVOKED)
                || nextStatus == OrganizerMembershipStatus.INVITED) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        boolean wasActiveOwner = member.getRole() == OrganizerMemberRole.OWNER
                && member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE;
        boolean remainsActiveOwner = nextRole == OrganizerMemberRole.OWNER
                && nextStatus == OrganizerMembershipStatus.ACTIVE;
        if (wasActiveOwner && !remainsActiveOwner) {
            long activeOwners = memberRepository.countByOrganizerIdAndRoleAndMembershipStatus(
                    organizerId, OrganizerMemberRole.OWNER, OrganizerMembershipStatus.ACTIVE);
            if (activeOwners <= 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "LAST_OWNER_CANNOT_BE_REMOVED");
            }
        }

        boolean changed = member.getRole() != nextRole || member.getMembershipStatus() != nextStatus;
        member.setRole(nextRole);
        member.setMembershipStatus(nextStatus);
        if (nextStatus != OrganizerMembershipStatus.ACTIVE) revokeAssignments(organizerId, member.getUserId());
        if (changed) notifyMember(member.getUserId(), "ORGANIZER_MEMBER_CHANGED", "Quyền Ban tổ chức đã thay đổi",
                "Vai trò hoặc trạng thái thành viên của bạn đã thay đổi.", "/organizer/my-events");
        if (nextStatus == OrganizerMembershipStatus.ACTIVE && member.getJoinedAt() == null) {
            member.setJoinedAt(LocalDateTime.now());
        }
        return toMemberItem(memberRepository.save(member));
    }

    @Transactional
    public void revokeMember(String organizerId, String memberId, String authorization) {
        lockOrganization(organizerId);
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = memberRepository.findById(memberId)
                .filter(m -> organizerId.equals(m.getOrganizerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_MEMBER_NOT_FOUND"));

        requireMemberManager(access, member);
        if (member.getMembershipStatus() == OrganizerMembershipStatus.INVITED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_INVITATION_NOT_ACCEPTED");
        }
        if (member.getRole() == OrganizerMemberRole.OWNER
                && member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE) {
            long activeOwners = memberRepository.countByOrganizerIdAndRoleAndMembershipStatus(
                    organizerId, OrganizerMemberRole.OWNER, OrganizerMembershipStatus.ACTIVE);
            if (activeOwners <= 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "LAST_OWNER_CANNOT_BE_REMOVED");
            }
        }
        if (member.getMembershipStatus() == OrganizerMembershipStatus.REVOKED) return;
        member.setMembershipStatus(OrganizerMembershipStatus.REVOKED);
        memberRepository.save(member);
        revokeAssignments(organizerId, member.getUserId());
        notifyMember(member.getUserId(), "ORGANIZER_MEMBER_REVOKED", "Quyền Ban tổ chức đã bị thu hồi",
                "Bạn đã bị thu hồi tư cách thành viên Ban tổ chức.", "/organizer/my-events");
    }

    @Transactional(readOnly = true)
    public List<EventAssignmentItem> listAssignments(String organizerId, String memberId, String authorization) {
        organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = activeMember(organizerId, memberId);
        Map<String, StaffAssignment> assignments = assignmentRepository.findByUserIdAndStatus(
                member.getUserId(), StaffAssignmentStatus.ACTIVE).stream()
                .collect(Collectors.toMap(a -> a.getEvent().getId(), a -> a, (first, ignored) -> first));
        return eventRepository.findByPrimaryOrganizerId(organizerId).stream()
                .sorted(Comparator.comparing(Event::getTitle, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .map(event -> {
                    StaffAssignment assignment = assignments.get(event.getId());
                    return new EventAssignmentItem(event.getId(), event.getTitle(),
                            assignment == null ? null : assignment.getRole().name(),
                            assignment != null && !organizerId.equals(assignment.getOrganizerScopeId()));
                }).toList();
    }

    @Transactional
    public void setAssignment(String organizerId, String memberId, String eventId, String authorization, String rawRole) {
        lockOrganization(organizerId);
        OrganizerAccess actor = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = activeMember(organizerId, memberId);
        requireMemberManager(actor, member);
        Event event = eventRepository.findByIdForUpdate(eventId)
                .filter(e -> organizerId.equals(e.getPrimaryOrganizerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        if (member.getRole() == OrganizerMemberRole.OWNER || member.getRole() == OrganizerMemberRole.ADMIN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_ACCESS_INHERITED");
        }
        StaffAssignment existing = assignmentRepository.findByEventIdAndUserId(eventId, member.getUserId()).orElse(null);
        if (existing != null && !organizerId.equals(existing.getOrganizerScopeId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_ASSIGNMENT_INDEPENDENT");
        }
        if (rawRole == null || rawRole.isBlank()) {
            if (existing == null || existing.getStatus() != StaffAssignmentStatus.ACTIVE) return;
            revokeAssignment(existing);
            notifyMember(member.getUserId(), "ORGANIZER_EVENT_ASSIGNMENT_REVOKED", "Quyền sự kiện đã bị thu hồi",
                    "Bạn đã được gỡ phân công khỏi sự kiện " + event.getTitle() + ".", "/organizer/my-events");
            return;
        }
        StaffRole role;
        try {
            role = StaffRole.valueOf(rawRole);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_EVENT_ASSIGNMENT_ROLE");
        }
        if (role == StaffRole.OWNER || role == StaffRole.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "INVALID_EVENT_ASSIGNMENT_ROLE");
        }
        StaffAssignment assignment = existing == null
                ? StaffAssignment.builder().event(event).organizerScopeId(organizerId).userId(member.getUserId()).build()
                : existing;
        if (assignment.getRole() == role && assignment.getStatus() == StaffAssignmentStatus.ACTIVE) return;
        assignment.setStatus(StaffAssignmentStatus.ACTIVE);
        assignment.setRole(role);
        assignment.setRevokedAt(null);
        assignment.setAssignedAt(LocalDateTime.now());
        assignmentRepository.save(assignment);
        notifyMember(member.getUserId(), "ORGANIZER_EVENT_ASSIGNED", "Bạn được phân công vào sự kiện",
                event.getTitle(), "/organizer/events/" + eventId + "/manage");
    }

    private OrganizerMember activeMember(String organizerId, String memberId) {
        return memberRepository.findById(memberId)
                .filter(member -> organizerId.equals(member.getOrganizerId()) && member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_MEMBER_NOT_FOUND"));
    }

    private void revokeAssignments(String organizerId, String userId) {
        assignmentRepository.findByOrganizerScopeIdAndUserId(organizerId, userId).stream()
                .filter(assignment -> assignment.getStatus() == StaffAssignmentStatus.ACTIVE)
                .forEach(this::revokeAssignment);
    }

    private void revokeAssignment(StaffAssignment assignment) {
        assignment.setStatus(StaffAssignmentStatus.REVOKED);
        assignment.setRevokedAt(LocalDateTime.now());
        assignmentRepository.save(assignment);
    }

    EventOrganizer resolveActiveOrganizer(String idOrSlug) {
        if (idOrSlug == null || idOrSlug.isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND");
        }
        EventOrganizer org = organizerRepository.findById(idOrSlug)
                .or(() -> organizerRepository.findBySlug(idOrSlug))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        if (org.getStatus() == EventOrganizerStatus.REVOKED) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND");
        }
        return org;
    }

    private MyOrganizationItem toMyOrganizationItem(EventOrganizer org, String userId, String role, Set<String> permissions) {
        var eventIds = eventRepository.findEventIdsByOrganizerIds(List.of(org.getId()));
        long manageableEventCount = "STAFF".equals(role)
                ? assignmentRepository.findByUserIdAndStatus(userId, StaffAssignmentStatus.ACTIVE).stream()
                        .filter(assignment -> eventIds.contains(assignment.getEvent().getId()))
                        .filter(assignment -> assignment.getOrganizerScopeId() == null
                                || org.getId().equals(assignment.getOrganizerScopeId()))
                        .count()
                : eventIds.size();
        return new MyOrganizationItem(
                org.getId(),
                org.getSlug(),
                org.getName(),
                org.getAvatarUrl(),
                org.getCoverImage(),
                org.getDescription(),
                org.getContactInformation(),
                verificationName(org),
                statusName(org),
                role,
                permissions,
                manageableEventCount,
                toUtc(org.getCreatedAt()), org.publicProfileKind()
        );
    }

    private MemberItem toMemberItem(OrganizerMember member) {
        String name = null;
        String email = null;
        if (member.getUserId() != null) {
            try {
                InternalUserResponse userResp = userInternalServiceClient.getUserById(member.getUserId());
                if (userResp != null) {
                    name = userResp.getFullName();
                    email = userResp.getEmail();
                }
            } catch (Exception ignored) {
                // Giữ null khi user-service không khả dụng để không chặn danh sách thành viên.
            }
        }
        return new MemberItem(
                member.getId(),
                member.getOrganizerId(),
                member.getUserId(),
                name,
                email,
                member.getRole().name(),
                member.getMembershipStatus().name(),
                member.getInvitedBy(),
                toUtc(member.getJoinedAt()),
                toUtc(member.getCreatedAt())
        );
    }

    private static OrganizerMemberRole parseRole(String rawRole, OrganizerMemberRole defaultRole) {
        if (rawRole == null || rawRole.isBlank()) {
            if (defaultRole != null) return defaultRole;
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ORGANIZER_ROLE");
        }
        try {
            return OrganizerMemberRole.valueOf(rawRole.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ORGANIZER_ROLE");
        }
    }

    private static OrganizerMembershipStatus parseStatus(String rawStatus) {
        try {
            return OrganizerMembershipStatus.valueOf(rawStatus.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_MEMBERSHIP_STATUS");
        }
    }

    private static String verificationName(EventOrganizer org) {
        return org.getVerificationStatus() != null
                ? org.getVerificationStatus().name()
                : OrganizerVerificationStatus.UNVERIFIED.name();
    }

    private static String statusName(EventOrganizer org) {
        return org.getStatus() != null ? org.getStatus().name() : EventOrganizerStatus.ACTIVE.name();
    }

    private static Instant toUtc(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static String profileKind(String value) {
        if (value == null || value.equals("ORGANIZER")) return "ORGANIZER";
        if (value.equals("ARTIST")) return "ARTIST";
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_CREATOR_PROFILE_KIND");
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
