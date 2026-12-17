package com.haloticket.booking_service.service.impl;

import com.haloticket.booking_service.dto.request.*;
import com.haloticket.booking_service.dto.response.*;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class SaleGuardTest {
    @Test void saleBoundariesAreEnforcedForDirectRequests() {
        var request = new BookingCreateRequest();
        var line = new BookingItemRequest();
        line.setTicketTypeId("vip");
        request.setItems(List.of(line));
        var event = new EventResponse();
        var start = LocalDateTime.of(2026,12,19,12,0);
        event.setTickets(List.of(new EventResponse.SaleTier("vip",null,start,start.plusHours(1))));
        assertThrows(ResponseStatusException.class, () -> BookingServiceImpl.validateSaleWindow(request,event,start.minusSeconds(1)));
        BookingServiceImpl.validateSaleWindow(request,event,start);
        event.setTicketsSync(new EventResponse.TicketsSync("UNAVAILABLE"));
        assertEquals(503, assertThrows(ResponseStatusException.class,
            () -> BookingServiceImpl.validateSaleWindow(request,event,start)).getStatusCode().value());
        event.setTicketsSync(null);
        assertThrows(ResponseStatusException.class, () -> BookingServiceImpl.validateSaleWindow(request,event,start.plusHours(1)));
        event.setTicketSaleStartDate(start.plusMinutes(10));
        assertThrows(ResponseStatusException.class, () -> BookingServiceImpl.validateSaleWindow(request,event,start));
    }
}
