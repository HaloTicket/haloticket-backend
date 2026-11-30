package com.haloticket.event_service.shared.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.time.LocalDateTime;
import java.util.List;

/** Client Feign gọi API nội bộ của ticket-service để xác minh lượt tham dự thực tế cho đánh giá sự kiện. */
@FeignClient(
        name = "ticket-service",
        contextId = "ticketAttendanceClient",
        path = "/api/internal/tickets/attendance",
        configuration = InternalTokenFeignConfig.class
)
public interface TicketAttendanceClient {

    @GetMapping("/events/{eventId}/users/{userId}")
    AttendanceVerificationResponse getEventUserAttendance(
            @PathVariable("eventId") String eventId,
            @PathVariable("userId") String userId);

    @GetMapping("/users/{userId}")
    List<UserAttendanceRecord> getUserAttendances(@PathVariable("userId") String userId);

    @GetMapping("/events/{eventId}/attendees")
    List<EventAttendeeRecord> getEventAttendees(@PathVariable("eventId") String eventId);

    record AttendanceVerificationResponse(
            boolean hasOwnedTicket,
            boolean hasValidCheckin,
            boolean hasInvalidatedAttendance,
            List<CheckedInTicketRecord> verifiedAttendances
    ) {}

    record CheckedInTicketRecord(
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt,
            String acquisitionType,
            boolean freeTicket
    ) {}

    record UserAttendanceRecord(
            String eventId,
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt
    ) {}

    record EventAttendeeRecord(
            String userId,
            String ticketId,
            String showtimeId,
            LocalDateTime checkedInAt
    ) {}
}
