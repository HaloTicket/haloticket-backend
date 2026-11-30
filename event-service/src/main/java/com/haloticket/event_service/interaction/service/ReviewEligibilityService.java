package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.EligibleEventItem;
import com.haloticket.event_service.interaction.dto.InteractionDtos.ReviewEligibilityResponse;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.AttendanceVerificationResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.CheckedInTicketRecord;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.UserAttendanceRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/** Xác minh điều kiện đánh giá sự kiện ở backend (vé hợp lệ, đã check-in, suất diễn kết thúc, không xung đột lợi ích). */
@Service
@RequiredArgsConstructor
public class ReviewEligibilityService {

    public record VerifiedEligibility(
            ReviewEligibilityResponse response,
            Event event,
            String organizerId,
            CheckedInTicketRecord attendance,
            ReviewDocument softDeletedExisting
    ) {}

    private final EventRepository eventRepository;
    private final EventOrganizerRepository organizerRepository;
    private final ReviewRepository reviewRepository;
    private final OrganizerAccessService organizerAccessService;
    private final TicketAttendanceClient ticketAttendanceClient;

    @Transactional(readOnly = true)
    public VerifiedEligibility verifyForUser(String eventId, String userId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new InteractionException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND", "Không tìm thấy sự kiện"));

        if (userId == null || userId.isBlank()) {
            return new VerifiedEligibility(
                    new ReviewEligibilityResponse(false, "UNAUTHENTICATED", null, false, null, false),
                    event, OrganizerAccessService.resolvePrimaryOrganizerId(event), null, null);
        }

        Optional<ReviewDocument> existingOpt = reviewRepository.findByUserIdAndEventId(userId, eventId);
        ReviewDocument softDeleted = null;
        if (existingOpt.isPresent()) {
            ReviewDocument existing = existingOpt.get();
            if (existing.getStatus() == ReviewStatus.PUBLISHED) {
                return new VerifiedEligibility(
                        new ReviewEligibilityResponse(false, "REVIEW_ALREADY_EXISTS", existing.getId(), true, existing.getCreatedAt(), true),
                        event, existing.getOrganizerId(), null, null);
            }
            if (existing.getStatus() == ReviewStatus.HIDDEN) {
                return new VerifiedEligibility(
                        new ReviewEligibilityResponse(false, "REVIEW_HIDDEN", existing.getId(), false, existing.getCreatedAt(), true),
                        event, existing.getOrganizerId(), null, null);
            }
            if (existing.getStatus() == ReviewStatus.DELETED) {
                softDeleted = existing;
            }
        }

        if (organizerAccessService.hasConflictOfInterest(userId, event)) {
            return new VerifiedEligibility(
                    new ReviewEligibilityResponse(false, "REVIEW_CONFLICT_OF_INTEREST", null, false, null, false),
                    event, OrganizerAccessService.resolvePrimaryOrganizerId(event), null, softDeleted);
        }

        AttendanceVerificationResponse attendanceResp;
        try {
            attendanceResp = ticketAttendanceClient.getEventUserAttendance(eventId, userId);
        } catch (Exception ex) {
            throw new InteractionException(HttpStatus.SERVICE_UNAVAILABLE, "ATTENDANCE_VERIFICATION_UNAVAILABLE",
                    "Không thể xác minh lượt tham dự sự kiện lúc này");
        }

        if (attendanceResp == null || !attendanceResp.hasValidCheckin() || attendanceResp.verifiedAttendances() == null
                || attendanceResp.verifiedAttendances().isEmpty()) {
            String reason = (attendanceResp != null && attendanceResp.hasOwnedTicket() && !attendanceResp.hasInvalidatedAttendance())
                    ? "TICKET_NOT_CHECKED_IN"
                    : "REVIEW_NOT_ELIGIBLE";
            return new VerifiedEligibility(
                    new ReviewEligibilityResponse(false, reason, null, false, null, false),
                    event, OrganizerAccessService.resolvePrimaryOrganizerId(event), null, softDeleted);
        }

        Map<String, EventShowtime> showtimesById = event.getShowtimes() == null
                ? Map.of()
                : event.getShowtimes().stream().filter(s -> s.getId() != null)
                        .collect(Collectors.toMap(EventShowtime::getId, s -> s, (a, b) -> a));

        LocalDateTime now = LocalDateTime.now();
        CheckedInTicketRecord eligibleAttendance = null;
        LocalDateTime matchedEnd = null;
        LocalDateTime earliestPendingEnd = null;

        for (CheckedInTicketRecord record : attendanceResp.verifiedAttendances()) {
            LocalDateTime endTime = resolveEndTime(event, showtimesById, record.showtimeId());
            if (endTime == null) {
                continue;
            }
            if (event.getEventStatus() == EventStatus.CANCELLED) {
                boolean happenedBeforeCancel = !endTime.isAfter(now)
                        && (record.checkedInAt() == null || !record.checkedInAt().isAfter(endTime));
                if (!happenedBeforeCancel) {
                    continue;
                }
            }
            if (!endTime.isAfter(now)) {
                if (eligibleAttendance == null || endTime.isBefore(matchedEnd)) {
                    eligibleAttendance = record;
                    matchedEnd = endTime;
                }
            } else if (earliestPendingEnd == null || endTime.isBefore(earliestPendingEnd)) {
                earliestPendingEnd = endTime;
            }
        }

        String organizerId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        if (eligibleAttendance == null) {
            String reason = event.getEventStatus() == EventStatus.CANCELLED ? "REVIEW_NOT_ELIGIBLE" : "SHOWTIME_NOT_ENDED";
            return new VerifiedEligibility(
                    new ReviewEligibilityResponse(false, reason, null, false, InteractionHelper.toInstant(earliestPendingEnd), true),
                    event, organizerId, null, softDeleted);
        }

        return new VerifiedEligibility(
                new ReviewEligibilityResponse(true, "ELIGIBLE", null, false, InteractionHelper.toInstant(matchedEnd), true),
                event, organizerId, eligibleAttendance, softDeleted);
    }

    @Transactional(readOnly = true)
    public List<EligibleEventItem> getEligibleEvents(String userId) {
        List<UserAttendanceRecord> records;
        try {
            records = ticketAttendanceClient.getUserAttendances(userId);
        } catch (Exception ex) {
            throw new InteractionException(HttpStatus.SERVICE_UNAVAILABLE, "ATTENDANCE_VERIFICATION_UNAVAILABLE",
                    "Không thể xác minh danh sách sự kiện đã tham dự");
        }
        if (records == null || records.isEmpty()) {
            return List.of();
        }

        Map<String, List<UserAttendanceRecord>> byEvent = records.stream()
                .filter(r -> r.eventId() != null && !r.eventId().isBlank())
                .collect(Collectors.groupingBy(UserAttendanceRecord::eventId, LinkedHashMap::new, Collectors.toList()));

        Map<String, Event> eventsMap = new HashMap<>();
        eventRepository.findAllById(byEvent.keySet()).forEach(e -> eventsMap.put(e.getId(), e));

        Set<String> orgIds = new LinkedHashSet<>();
        for (Event e : eventsMap.values()) {
            String orgId = OrganizerAccessService.resolvePrimaryOrganizerId(e);
            if (orgId != null) orgIds.add(orgId);
        }
        Map<String, EventOrganizer> orgsMap = orgIds.isEmpty()
                ? Map.of()
                : organizerRepository.findByIdIn(orgIds).stream().collect(Collectors.toMap(EventOrganizer::getId, o -> o));

        Set<String> alreadyReviewedEventIds = reviewRepository
                .findByUserIdAndStatusIn(userId, List.of(ReviewStatus.PUBLISHED, ReviewStatus.HIDDEN))
                .stream()
                .map(ReviewDocument::getEventId)
                .collect(Collectors.toSet());

        LocalDateTime now = LocalDateTime.now();
        List<EligibleEventItem> result = new ArrayList<>();

        for (Map.Entry<String, List<UserAttendanceRecord>> entry : byEvent.entrySet()) {
            String eventId = entry.getKey();
            if (alreadyReviewedEventIds.contains(eventId)) continue;
            Event event = eventsMap.get(eventId);
            if (event == null) continue;
            if (organizerAccessService.hasConflictOfInterest(userId, event)) continue;

            Map<String, EventShowtime> showtimesById = event.getShowtimes() == null
                    ? Map.of()
                    : event.getShowtimes().stream().filter(s -> s.getId() != null)
                            .collect(Collectors.toMap(EventShowtime::getId, s -> s, (a, b) -> a));

            UserAttendanceRecord best = null;
            LocalDateTime bestEnd = null;
            for (UserAttendanceRecord rec : entry.getValue()) {
                LocalDateTime endTime = resolveEndTime(event, showtimesById, rec.showtimeId());
                if (endTime == null || endTime.isAfter(now)) continue;
                if (event.getEventStatus() == EventStatus.CANCELLED
                        && rec.checkedInAt() != null && rec.checkedInAt().isAfter(endTime)) {
                    continue;
                }
                if (best == null || endTime.isBefore(bestEnd)) {
                    best = rec;
                    bestEnd = endTime;
                }
            }
            if (best == null) continue;

            String orgId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
            EventOrganizer org = orgId != null ? orgsMap.get(orgId) : null;
            String thumb = event.getThumbnailUrl() != null ? event.getThumbnailUrl() : event.getBannerUrl();
            result.add(new EligibleEventItem(
                    event.getId(),
                    event.getTitle(),
                    thumb,
                    orgId,
                    InteractionHelper.displayOrganizerName(org),
                    InteractionHelper.toInstant(best.checkedInAt()),
                    Instant.from(InteractionHelper.toInstant(bestEnd)),
                    true
            ));
        }
        return result;
    }

    private static LocalDateTime resolveEndTime(Event event, Map<String, EventShowtime> showtimesById, String showtimeId) {
        if (showtimeId != null && showtimesById.containsKey(showtimeId)) {
            LocalDateTime stEnd = showtimesById.get(showtimeId).getEndTime();
            if (stEnd != null) return stEnd;
        }
        return event.getEndTime();
    }
}
