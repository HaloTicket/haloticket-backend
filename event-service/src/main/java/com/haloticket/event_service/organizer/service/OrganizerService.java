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
import com.haloticket.event_service.member.dto.EventMemberInviteRequest;
import com.haloticket.event_service.member.model.StaffRole;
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
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserInviteResponse;
import com.haloticket.event_service.shared.client.UserServiceClient;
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
    private final EventRepository eventRepository;
    private final EventResponseMapper eventResponseMapper;
    private final OrganizerAccessService organizerAccessService;
    private final OrganizerSlugger slugger;
    private final CallerIds callers;
    private final UserServiceClient userServiceClient;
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
                        .map(eventResponseMapper::toEventResponse)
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
                    return toMyOrganizationItem(org, m.getRole().name(), permissions);
                })
                .sorted(Comparator.comparing(MyOrganizationItem::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    @Transactional
    public MyOrganizationItem createOrganization(String authorization, OrganizationCreateRequest request) {
        OrganizerEligibilityResponse eligibility = requireEligibleOrganizer(authorization);
        String userId = eligibility.userId();
        if (request == null || request.name() == null || request.name().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ORGANIZER_NAME");
        }
        String cleanName = request.name().trim();
        EventOrganizer organizer = EventOrganizer.builder()
                .userId(userId)
                .name(cleanName)
                .profileKind(profileKind(request.profileKind()))
                .slug(slugger.uniqueSlug(cleanName))
                .avatarUrl(trimToNull(request.logo()))
                .coverImage(trimToNull(request.coverImage()))
                .description(trimToNull(request.description()))
                .contactInformation(trimToNull(request.contactInformation()))
                .verificationStatus(OrganizerVerificationStatus.UNVERIFIED)
                .status(EventOrganizerStatus.ACTIVE)
                .build();
        organizer = organizerRepository.save(organizer);

        OrganizerMember ownerMember = OrganizerMember.builder()
                .organizerId(organizer.getId())
                .userId(userId)
                .role(OrganizerMemberRole.OWNER)
                .membershipStatus(OrganizerMembershipStatus.ACTIVE)
                .invitedBy(userId)
                .joinedAt(LocalDateTime.now())
                .build();
        memberRepository.save(ownerMember);

        Set<String> permissions = OrganizerRolePermissions.of(OrganizerMemberRole.OWNER).stream()
                .map(Enum::name)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return toMyOrganizationItem(organizer, OrganizerMemberRole.OWNER.name(), permissions);
    }

    @Transactional(readOnly = true)
    public MyOrganizationItem getOrganizationDetail(String organizerId, String authorization) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_READ, authorization);
        EventOrganizer org = organizerRepository.findById(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        String role = access.role() != null ? access.role().name() : (access.platformAdmin() ? "PLATFORM_ADMIN" : null);
        Set<String> perms = access.permissions().stream().map(Enum::name).collect(Collectors.toCollection(LinkedHashSet::new));
        return toMyOrganizationItem(org, role, perms);
    }

    @Transactional
    public MyOrganizationItem updateOrganization(String organizerId, String authorization, OrganizationUpdateRequest request) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_UPDATE, authorization);
        EventOrganizer org = organizerRepository.findById(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        if (request != null) {
            if (request.name() != null) {
                if (request.name().trim().isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ORGANIZER_NAME");
                }
                org.setName(request.name().trim());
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
            if (request.profileKind() != null) {
                org.setProfileKind(profileKind(request.profileKind()));
            }
        }
        org = organizerRepository.save(org);
        String role = access.role() != null ? access.role().name() : (access.platformAdmin() ? "PLATFORM_ADMIN" : null);
        Set<String> perms = access.permissions().stream().map(Enum::name).collect(Collectors.toCollection(LinkedHashSet::new));
        return toMyOrganizationItem(org, role, perms);
    }

    @Transactional(readOnly = true)
    public List<MemberItem> listMembers(String organizerId, String authorization) {
        organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_READ, authorization);
        List<OrganizerMember> members = memberRepository.findByOrganizerIdOrderByCreatedAtAsc(organizerId);
        return members.stream().map(this::toMemberItem).toList();
    }

    @Transactional
    public MemberItem addMember(String organizerId, String authorization, MemberAddRequest request) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_MEMBER_REQUEST");
        }
        OrganizerMemberRole role = parseRole(request.role(), OrganizerMemberRole.STAFF);
        if (role == OrganizerMemberRole.OWNER && !access.platformAdmin() && access.role() != OrganizerMemberRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        String targetUserId = resolveTargetUserId(request);
        Optional<OrganizerMember> existingOpt = memberRepository.findByOrganizerIdAndUserId(organizerId, targetUserId);
        OrganizerMember saved;
        if (existingOpt.isPresent()) {
            OrganizerMember existing = existingOpt.get();
            if (existing.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_MEMBER_ALREADY_EXISTS");
            }
            existing.setRole(role);
            existing.setMembershipStatus(OrganizerMembershipStatus.ACTIVE);
            existing.setInvitedBy(access.userId());
            if (existing.getJoinedAt() == null) {
                existing.setJoinedAt(LocalDateTime.now());
            }
            saved = memberRepository.save(existing);
        } else {
            OrganizerMember created = OrganizerMember.builder()
                    .organizerId(organizerId)
                    .userId(targetUserId)
                    .role(role)
                    .membershipStatus(OrganizerMembershipStatus.ACTIVE)
                    .invitedBy(access.userId())
                    .joinedAt(LocalDateTime.now())
                    .build();
            saved = memberRepository.save(created);
        }
        return toMemberItem(saved);
    }

    @Transactional
    public MemberItem updateMember(String organizerId, String memberId, String authorization, MemberUpdateRequest request) {
        OrganizerAccess access = organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = memberRepository.findById(memberId)
                .filter(m -> organizerId.equals(m.getOrganizerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_MEMBER_NOT_FOUND"));

        if (request == null) {
            return toMemberItem(member);
        }

        OrganizerMemberRole nextRole = request.role() != null && !request.role().isBlank()
                ? parseRole(request.role(), null)
                : member.getRole();
        OrganizerMembershipStatus nextStatus = request.membershipStatus() != null && !request.membershipStatus().isBlank()
                ? parseStatus(request.membershipStatus())
                : member.getMembershipStatus();

        if (nextRole == OrganizerMemberRole.OWNER && member.getRole() != OrganizerMemberRole.OWNER
                && !access.platformAdmin() && access.role() != OrganizerMemberRole.OWNER) {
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

        member.setRole(nextRole);
        member.setMembershipStatus(nextStatus);
        if (nextStatus == OrganizerMembershipStatus.ACTIVE && member.getJoinedAt() == null) {
            member.setJoinedAt(LocalDateTime.now());
        }
        return toMemberItem(memberRepository.save(member));
    }

    @Transactional
    public void revokeMember(String organizerId, String memberId, String authorization) {
        organizerAccessService.require(organizerId, OrganizerPermission.ORGANIZER_MEMBER_MANAGE, authorization);
        OrganizerMember member = memberRepository.findById(memberId)
                .filter(m -> organizerId.equals(m.getOrganizerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_MEMBER_NOT_FOUND"));

        if (member.getRole() == OrganizerMemberRole.OWNER
                && member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE) {
            long activeOwners = memberRepository.countByOrganizerIdAndRoleAndMembershipStatus(
                    organizerId, OrganizerMemberRole.OWNER, OrganizerMembershipStatus.ACTIVE);
            if (activeOwners <= 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "LAST_OWNER_CANNOT_BE_REMOVED");
            }
        }
        member.setMembershipStatus(OrganizerMembershipStatus.REVOKED);
        memberRepository.save(member);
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

    private MyOrganizationItem toMyOrganizationItem(EventOrganizer org, String role, Set<String> permissions) {
        long manageableEventCount = eventRepository.findEventIdsByOrganizerIds(List.of(org.getId())).size();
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

    private OrganizerEligibilityResponse requireEligibleOrganizer(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
        try {
            OrganizerEligibilityResponse eligibility = userServiceClient.getOrganizerEligibility(authorization);
            if (eligibility == null || !eligibility.eligible() || eligibility.userId() == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EKYC_REQUIRED");
            }
            return eligibility;
        } catch (FeignException.Unauthorized | FeignException.Forbidden rejected) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EKYC_STATUS_UNAVAILABLE");
        }
    }

    private String resolveTargetUserId(MemberAddRequest request) {
        if (request.userId() != null && !request.userId().isBlank()) {
            return request.userId().trim();
        }
        if (request.email() != null && !request.email().isBlank()) {
            try {
                EventMemberInviteRequest inviteReq = new EventMemberInviteRequest();
                inviteReq.setEmail(request.email().trim());
                inviteReq.setRole(StaffRole.MANAGER);
                UserInviteResponse inviteResp = userInternalServiceClient.inviteUser(inviteReq);
                if (inviteResp != null && inviteResp.getUserId() != null && !inviteResp.getUserId().isBlank()) {
                    return inviteResp.getUserId();
                }
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "USER_SERVICE_UNAVAILABLE", e);
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "USER_IDENTIFIER_REQUIRED");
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
