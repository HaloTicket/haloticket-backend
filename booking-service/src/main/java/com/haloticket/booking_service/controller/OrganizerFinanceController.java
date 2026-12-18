package com.haloticket.booking_service.controller;

import com.haloticket.booking_service.client.EventServiceClient;
import com.haloticket.booking_service.controller.OrganizerBookingController.FinanceFactsResponse;
import com.haloticket.booking_service.repository.BookingRepository;
import com.haloticket.booking_service.repository.BookingRepository.EventFinanceFact;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequiredArgsConstructor
public class OrganizerFinanceController {
    private final BookingRepository bookings;
    private final EventServiceClient events;

    @PostMapping("/api/bookings/organizer/finance-facts")
    public ResponseEntity<List<FinanceFactsResponse>> financeFacts(
            @RequestBody List<String> ids, @RequestHeader("Authorization") String authorization) {
        if (ids.isEmpty() || ids.size() > 500 || ids.stream().anyMatch(id -> id == null || id.isBlank())
                || ids.stream().distinct().count() != ids.size()) {
            return ResponseEntity.badRequest().build();
        }
        var allowed = events.getMyEvents(authorization).stream().map(event -> event.getId()).collect(Collectors.toSet());
        if (!allowed.containsAll(ids)) return ResponseEntity.notFound().build();

        var byEvent = bookings.findPaidFinanceFactsByEventIds(ids).stream()
                .collect(Collectors.groupingBy(EventFinanceFact::getEventId));
        return ResponseEntity.ok(ids.stream().map(id -> {
            var rows = byEvent.getOrDefault(id, List.of());
            return new FinanceFactsResponse(id, rows.stream().map(EventFinanceFact::getBookingId).toList(),
                    rows.stream().mapToLong(row -> row.getAmount() == null ? 0L : Math.round(row.getAmount())).sum());
        }).toList());
    }
}
