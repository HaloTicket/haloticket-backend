package com.haloticket.event_service.organizer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.service.EventNotificationSupport;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.dto.AdminOrganizerDtos.*;
import com.haloticket.event_service.organizer.entity.OrganizerModerationEntry;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.repository.OrganizerModerationRepository;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class AdminOrganizerService {
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Person UNKNOWN = new Person(null, null);

    private final EventOrganizerRepository organizers;
    private final OrganizerMemberRepository members;
    private final EventRepository events;
    private final OrganizerModerationRepository history;
    private final UserInternalServiceClient users;
    private final EventNotificationSupport notifications;
    private final ObjectMapper json;

    @Transactional(readOnly = true)
    public List<Row> list() {
        Map<String, Person> people = new HashMap<>();
        return organizers.findForAdministration().stream()
                .map(org -> row(org, person(org.getUserId(), people),
                        members.countByOrganizerIdAndMembershipStatus(org.getId(), OrganizerMembershipStatus.ACTIVE),
                        events.countByOwningOrganizer(org.getId())))
                .toList();
    }

    @Transactional(readOnly = true)
    public Detail detail(String id) {
        EventOrganizer org = organizers.findById(id).filter(AdminOrganizerService::managed).orElseThrow(AdminOrganizerService::missing);
        Map<String, Person> people = new HashMap<>();
        LocalDateTime now = LocalDateTime.now();
        List<Event> owned = events.findByOrganizerReference(id).stream()
                .filter(e -> e.getDraftDeletedAt() == null && id.equals(OrganizerAccessService.resolvePrimaryOrganizerId(e)))
                .sorted(Comparator.comparing(Event::getStartTime, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Event::getId))
                .toList();
        List<OrganizerMember> membership = members.findByOrganizerIdOrderByCreatedAtAsc(id);
        List<OrganizerModerationEntry> decisions = history.findByOrganizerIdOrderByCreatedAtDescIdDesc(id);
        List<History> timeline = new ArrayList<>(decisions.stream()
                .map(entry -> new History(entry.getId(), entry.getStatus() == EventOrganizerStatus.SUSPENDED ? "SUSPENDED" : "RESTORED",
                        person(entry.getActorId(), people), entry.getCreatedAt(), entry.getReason()))
                .toList());
        Person owner = person(org.getUserId(), people);
        if (org.getCreatedAt() != null) timeline.add(new History("created", "CREATED", null, org.getCreatedAt(), null));

        Function<Event, EventItem> eventItem = e -> new EventItem(e.getId(), e.getTitle(), e.getStartTime(), e.getEndTime(),
                name(e.getEventApprovalStatus()), OrganizerOperationalStatus.salesStatus(e, org, now));
        EventItem firstApproved = owned.stream().map(e -> new AbstractMap.SimpleImmutableEntry<>(e, approvedAt(e)))
                .filter(entry -> entry.getValue() != null)
                .min(Map.Entry.comparingByValue()).map(entry -> eventItem.apply(entry.getKey())).orElse(null);
        long activeMembers = membership.stream().filter(AdminOrganizerService::active).count();
        Impact impact = new Impact(activeMembers,
                owned.stream().filter(e -> "ON_SALE".equals(OrganizerOperationalStatus.salesStatus(e, org, now))).count(),
                owned.stream().filter(e -> ongoing(e, now)).count(),
                owned.stream().filter(e -> e.getEventApprovalStatus() == EventApprovalStatus.PENDING
                        || e.getEventApprovalStatus() == EventApprovalStatus.UPDATE_PENDING).count());
        return new Detail(row(org, owner, activeMembers, owned.size()), org.getContactInformation(), org.getDescription(),
                firstApproved, impact, membership.stream()
                .map(m -> new Member(m.getId(), person(m.getUserId(), people), name(m.getRole()), m.getJoinedAt(),
                        name(m.getMembershipStatus()))).toList(), owned.stream().map(eventItem).toList(), timeline);
    }

    @Transactional
    public void changeStatus(String id, String actorId, Decision decision, boolean suspend) {
        String reason = decision == null || decision.reason() == null ? "" : decision.reason().strip();
        if (reason.isBlank() || reason.length() > 2000 || suspend && !Boolean.TRUE.equals(decision.acknowledged())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ORGANIZER_DECISION_INVALID");
        }
        if (actorId == null || actorId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACTOR_REQUIRED");
        }
        EventOrganizer org = organizers.findByIdForUpdate(id)
                .filter(AdminOrganizerService::managed).orElseThrow(AdminOrganizerService::missing);
        EventOrganizerStatus next = suspend ? EventOrganizerStatus.SUSPENDED : EventOrganizerStatus.ACTIVE;
        if (status(org) == next) return;

        org.setStatus(next);
        if (suspend) org.setLastSuspendedAt(Instant.now());
        history.save(OrganizerModerationEntry.builder().organizerId(id).actorId(actorId).status(next)
                .reason(reason).createdAt(LocalDateTime.now()).build());

        Set<String> recipients = new LinkedHashSet<>();
        recipients.add(org.getUserId());
        members.findByOrganizerIdOrderByCreatedAtAsc(id).stream().filter(AdminOrganizerService::active)
                .map(OrganizerMember::getUserId).forEach(recipients::add);
        String title = suspend ? "Ban tổ chức bị đình chỉ" : "Ban tổ chức được khôi phục";
        for (String recipient : recipients) {
            notifications.publish(recipient, suspend ? "ORGANIZER_SUSPENDED" : "ORGANIZER_RESTORED",
                    title, org.getName() + " — " + reason, Map.of("organizerId", id));
        }
    }

    private Person person(String id, Map<String, Person> cache) {
        if (id == null || id.isBlank()) return UNKNOWN;
        return cache.computeIfAbsent(id, key -> {
            try {
                var user = users.getUserById(key);
                return user == null ? UNKNOWN : new Person(user.getFullName(), user.getEmail());
            } catch (FeignException.NotFound missingUser) {
                return UNKNOWN;
            }
        });
    }

    private Instant approvedAt(Event event) {
        if (event.getModerationHistory() == null) return null;
        try {
            for (JsonNode decision : json.readTree(event.getModerationHistory())) {
                if ("APPROVED".equals(decision.path("action").asText())) {
                    return Instant.parse(decision.path("decidedAt").asText());
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | java.time.DateTimeException malformed) {
            return null;
        }
        return null;
    }

    private static Row row(EventOrganizer org, Person owner, long memberCount, long eventCount) {
        var email = EMAIL.matcher(Objects.toString(org.getContactInformation(), ""));
        return new Row(org.getId(), org.getName(), org.getAvatarUrl(), email.find() ? email.group() : null,
                owner, memberCount, eventCount, status(org).name(), org.getCreatedAt());
    }

    private static boolean ongoing(Event event, LocalDateTime now) {
        return (event.getEventStatus() == EventStatus.APPROVED || event.getEventStatus() == EventStatus.LIVE)
                && event.getStartTime() != null && event.getEndTime() != null
                && !now.isBefore(event.getStartTime()) && now.isBefore(event.getEndTime());
    }

    private static boolean active(OrganizerMember member) {
        return member.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE;
    }

    private static boolean managed(EventOrganizer org) {
        return "ORGANIZER".equals(org.publicProfileKind()) && org.getStatus() != EventOrganizerStatus.REVOKED;
    }

    private static EventOrganizerStatus status(EventOrganizer org) {
        return org.getStatus() == null ? EventOrganizerStatus.ACTIVE : org.getStatus();
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND");
    }
}
