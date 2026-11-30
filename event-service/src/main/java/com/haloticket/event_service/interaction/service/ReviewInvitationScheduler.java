package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.EventAttendeeRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Tác vụ định kỳ quét các sự kiện đã kết thúc hoàn toàn (kể cả mọi suất diễn) để gửi lời mời đánh giá
 * {@code REVIEW_ELIGIBLE_REMINDER} cho người tham dự đã check-in hợp lệ và chưa đánh giá.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReviewInvitationScheduler {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final EventRepository eventRepository;
    private final EventOrganizerRepository organizerRepository;
    private final ReviewRepository reviewRepository;
    private final OrganizerAccessService organizerAccessService;
    private final TicketAttendanceClient ticketAttendanceClient;
    private final InteractionNotificationService notificationService;
    private final AtomicReference<String> lastEventIdCursor = new AtomicReference<>("");

    @Value("${interaction.review-reminder.enabled:true}")
    private boolean enabled = true;

    @Value("${interaction.review-reminder.lookback-hours:48}")
    private int lookbackHours = 48;

    @Value("${interaction.review-reminder.max-events-per-run:50}")
    private int maxEventsPerRun = 50;

    @Value("${interaction.review-reminder.attendee-batch-size:200}")
    private int attendeeBatchSize = 200;

    public void resetCursor() {
        lastEventIdCursor.set("");
    }

    @Scheduled(fixedDelayString = "${interaction.review-reminder.poll-ms:300000}",
            initialDelayString = "${interaction.review-reminder.initial-delay-ms:60000}")
    @Transactional(readOnly = true)
    public void pollCompletedEvents() {
        if (!enabled) {
            return;
        }
        reconcileCompletedEvents(LocalDateTime.now(VN_ZONE));
    }

    @Transactional(readOnly = true)
    public int reconcileCompletedEvents(LocalDateTime now) {
        return reconcileCompletedEvents(now, lookbackHours, maxEventsPerRun);
    }

    @Transactional(readOnly = true)
    public int reconcileCompletedEvents(LocalDateTime now, int lookbackHours, int maxEventsPerRun) {
        LocalDateTime effectiveNow = now != null ? now : LocalDateTime.now(VN_ZONE);
        LocalDateTime windowStart = effectiveNow.minusHours(Math.max(1, lookbackHours));
        int effectiveMaxEvents = Math.max(1, maxEventsPerRun);

        String after = lastEventIdCursor.get();
        List<String> candidateIds = eventRepository.findCompletedCandidateEventIds(
                windowStart, effectiveNow, after, PageRequest.of(0, effectiveMaxEvents));
        if ((candidateIds == null || candidateIds.isEmpty()) && !after.isEmpty()) {
            after = "";
            candidateIds = eventRepository.findCompletedCandidateEventIds(
                    windowStart, effectiveNow, after, PageRequest.of(0, effectiveMaxEvents));
        }
        if (candidateIds == null || candidateIds.isEmpty()) {
            lastEventIdCursor.set("");
            return 0;
        }

        if (candidateIds.size() < effectiveMaxEvents) {
            // Đã quét hết vòng hiện tại; lần chạy kế tiếp quay về đầu cửa sổ để đối soát/thử lại các sự kiện lỗi trước đó.
            lastEventIdCursor.set("");
        } else {
            lastEventIdCursor.set(candidateIds.get(candidateIds.size() - 1));
        }

        Map<String, Event> byId = eventRepository.findByIdInWithShowtimes(candidateIds).stream()
                .collect(Collectors.toMap(Event::getId, e -> e, (a, b) -> a));
        List<Event> candidates = candidateIds.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .toList();

        int batchSize = Math.max(1, attendeeBatchSize);
        int enqueued = 0;
        for (Event event : candidates) {
            LocalDateTime effectiveEndTime = resolveEffectiveEndTime(event);
            if (effectiveEndTime == null
                    || effectiveEndTime.isBefore(windowStart)
                    || effectiveEndTime.isAfter(effectiveNow)) {
                continue;
            }

            List<EventAttendeeRecord> attendees;
            try {
                attendees = ticketAttendanceClient.getEventAttendees(event.getId());
            } catch (Exception ex) {
                log.warn("Không thể lấy danh sách tham dự sự kiện {} để gửi nhắc đánh giá; sẽ thử lại ở chu kỳ sau",
                        event.getId(), ex);
                continue;
            }
            if (attendees == null || attendees.isEmpty()) {
                continue;
            }

            Set<String> uniqueAttendeeIds = new LinkedHashSet<>();
            for (EventAttendeeRecord record : attendees) {
                if (record != null && record.userId() != null && !record.userId().isBlank()) {
                    uniqueAttendeeIds.add(record.userId().trim());
                }
            }
            if (uniqueAttendeeIds.isEmpty()) {
                continue;
            }
            List<String> attendeeUserIds = new ArrayList<>(uniqueAttendeeIds);

            Set<String> alreadyReviewed = reviewRepository
                    .findByEventIdAndStatusIn(event.getId(), List.of(ReviewStatus.PUBLISHED, ReviewStatus.HIDDEN))
                    .stream()
                    .map(ReviewDocument::getUserId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            String orgId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
            EventOrganizer organizer = orgId != null ? organizerRepository.findById(orgId).orElse(null) : null;

            for (int i = 0; i < attendeeUserIds.size(); i += batchSize) {
                List<String> batch = attendeeUserIds.subList(i, Math.min(i + batchSize, attendeeUserIds.size()));
                for (String userId : batch) {
                    if (alreadyReviewed.contains(userId)) {
                        continue;
                    }
                    if (organizerAccessService.hasConflictOfInterest(userId, event)) {
                        continue;
                    }
                    if (notificationService.notifyReviewEligibleReminder(event, organizer, userId)) {
                        enqueued++;
                    }
                }
            }
        }
        return enqueued;
    }

    private static LocalDateTime resolveEffectiveEndTime(Event event) {
        LocalDateTime maxEnd = event.getEndTime();
        if (event.getShowtimes() != null) {
            for (EventShowtime showtime : event.getShowtimes()) {
                if (showtime != null && showtime.getEndTime() != null) {
                    if (maxEnd == null || showtime.getEndTime().isAfter(maxEnd)) {
                        maxEnd = showtime.getEndTime();
                    }
                }
            }
        }
        return maxEnd;
    }
}
