package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.authz.EventAccessClient;
import com.haloticket.ticket_service.entity.Checkin;
import com.haloticket.ticket_service.entity.Ticket;
import com.haloticket.ticket_service.enums.CheckInStatus;
import com.haloticket.ticket_service.enums.TicketStatus;
import com.haloticket.ticket_service.repository.CheckinRepository;
import com.haloticket.ticket_service.repository.TicketRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;

/** API nội bộ để event-service xác minh lượt tham dự thực tế khi kiểm tra điều kiện đánh giá sự kiện. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/internal/tickets/attendance")
public class InternalAttendanceController {

    private final EventAccessClient access;
    private final CheckinRepository checkinRepository;
    private final TicketRepository ticketRepository;

    @GetMapping("/events/{eventId}/users/{userId}")
    public AttendanceVerificationResponse verifyEventUserAttendance(
            @RequestHeader(name = "X-Internal-Token", required = false) String token,
            @PathVariable String eventId,
            @PathVariable String userId) {
        if (!access.isInternal(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        List<Ticket> ownedTickets = ticketRepository.findByEventIdAndOwnerId(eventId, userId);
        boolean hasOwnedTicket = ownedTickets.stream()
                .anyMatch(t -> t.getStatus() != TicketStatus.REVOKED && t.getStatus() != TicketStatus.TRANSFERED);

        List<Checkin> validCheckins = checkinRepository.findValidAttendanceForEventAndUser(eventId, userId);
        List<Checkin> allCheckins = checkinRepository.findAllByEventAndUser(eventId, userId);

        boolean hasInvalidatedAttendance = validCheckins.isEmpty() && allCheckins.stream()
                .anyMatch(c -> c.getStatus() != CheckInStatus.VALID
                        || (c.getTicket() != null && c.getTicket().getStatus() == TicketStatus.REVOKED));

        List<CheckedInTicketRecord> verifiedAttendances = validCheckins.stream()
                .map(c -> {
                    Ticket t = c.getTicket();
                    String resolvedShowtime = resolveShowtimeId(c, t);
                    boolean freeTicket = t == null || t.getOriginalPrice() == null || t.getOriginalPrice().signum() == 0;
                    return new CheckedInTicketRecord(
                            t != null ? t.getId() : null,
                            resolvedShowtime,
                            c.getCheckedInAt(),
                            t != null ? t.getAcquisitionType() : null,
                            freeTicket
                    );
                })
                .toList();

        return new AttendanceVerificationResponse(
                hasOwnedTicket,
                !verifiedAttendances.isEmpty(),
                hasInvalidatedAttendance,
                verifiedAttendances
        );
    }

    @GetMapping("/users/{userId}")
    public List<UserAttendanceRecord> getUserAttendances(
            @RequestHeader(name = "X-Internal-Token", required = false) String token,
            @PathVariable String userId) {
        if (!access.isInternal(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        return checkinRepository.findValidAttendanceForUser(userId).stream()
                .map(c -> {
                    Ticket t = c.getTicket();
                    return new UserAttendanceRecord(
                            c.getEventId(),
                            t != null ? t.getId() : null,
                            resolveShowtimeId(c, t),
                            c.getCheckedInAt()
                    );
                })
                .toList();
    }

    @GetMapping("/events/{eventId}/attendees")
    public List<EventAttendeeRecord> getEventAttendees(
            @RequestHeader(name = "X-Internal-Token", required = false) String token,
            @PathVariable String eventId) {
        if (!access.isInternal(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        return checkinRepository.findValidAttendanceForEvent(eventId).stream()
                .map(c -> {
                    Ticket t = c.getTicket();
                    String userId = resolveCheckedInUserId(c, t);
                    if (userId == null || userId.isBlank()) {
                        return null;
                    }
                    return new EventAttendeeRecord(
                            userId,
                            t != null ? t.getId() : null,
                            resolveShowtimeId(c, t),
                            c.getCheckedInAt()
                    );
                })
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    private static String resolveCheckedInUserId(Checkin checkin, Ticket ticket) {
        if (checkin.getCheckedInUserId() != null && !checkin.getCheckedInUserId().isBlank()) {
            return checkin.getCheckedInUserId();
        }
        return ticket != null ? ticket.getOwnerId() : null;
    }

    private static String resolveShowtimeId(Checkin checkin, Ticket ticket) {
        if (checkin.getShowtimeId() != null && !checkin.getShowtimeId().isBlank()) {
            return checkin.getShowtimeId();
        }
        if (ticket == null) {
            return null;
        }
        if (ticket.getShowtimeId() != null && !ticket.getShowtimeId().isBlank()) {
            return ticket.getShowtimeId();
        }
        return ticket.getTicketType() != null ? ticket.getTicketType().getShowtimeId() : null;
    }

    public record AttendanceVerificationResponse(
            boolean hasOwnedTicket,
            boolean hasValidCheckin,
            boolean hasInvalidatedAttendance,
            List<CheckedInTicketRecord> verifiedAttendances
    ) {}

    public record CheckedInTicketRecord(
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt,
            String acquisitionType,
            boolean freeTicket
    ) {}

    public record UserAttendanceRecord(
            String eventId,
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt
    ) {}

    public record EventAttendeeRecord(
            String userId,
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt
    ) {}
}
