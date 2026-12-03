package com.haloticket.booking_service.controller;

import com.haloticket.booking_service.service.BookingReissueService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/bookings/admin/reconciliation/paid-without-tickets/{bookingId}")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminTicketReissueController {
    private final BookingReissueService service;

    public record ReissueRequest(Long expectedTickets, Long issuedTickets) {}

    @PostMapping("/reissue")
    public BookingReissueService.Outcome reissue(@PathVariable String bookingId, @RequestBody ReissueRequest preview) {
        if (preview.expectedTickets() == null || preview.issuedTickets() == null
                || preview.issuedTickets() < 0 || preview.expectedTickets() <= preview.issuedTickets()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ISSUANCE_PREVIEW");
        }
        return service.reissueForAdmin(bookingId, preview.expectedTickets(), preview.issuedTickets());
    }

    @GetMapping("/verification")
    public BookingReissueService.IssuanceState verify(@PathVariable String bookingId) {
        return service.verifyForAdmin(bookingId);
    }
}
