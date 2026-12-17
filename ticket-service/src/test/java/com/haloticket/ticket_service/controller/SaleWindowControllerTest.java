package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.authz.EventAccessClient;
import com.haloticket.ticket_service.entity.TicketType;
import com.haloticket.ticket_service.enums.TicketTypeStatus;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SaleWindowControllerTest {
    private final TicketTypeRepository types = mock(TicketTypeRepository.class);
    private final EventAccessClient access = mock(EventAccessClient.class);
    private final SaleWindowController controller = new SaleWindowController(types, access);

    @Test void rejectsMissingInternalToken() {
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> controller.windows(null, List.of("event"))).getStatusCode().value());
        verifyNoInteractions(types);
    }

    @Test void ignoresLegacyRowsAndCountsOnlyUnreservedStock() {
        when(access.isInternal("test")).thenReturn(true);
        var ids = List.of("event");
        var legacy = TicketType.builder().eventId("event").ticketTypeStatus(TicketTypeStatus.ACTIVE)
            .price(50d).totalQuantity(2).build();
        var show = TicketType.builder().eventId("event").showtimeId("show").ticketTypeStatus(TicketTypeStatus.ACTIVE)
            .price(100d).totalQuantity(5).reservedQuantity(4).build();
        when(types.findByEventIdIn(ids)).thenReturn(List.of(legacy, show));
        var rows = controller.windows("test", ids);
        assertEquals(1, rows.size());
        assertEquals(1, rows.getFirst().available());
        assertEquals(100d, rows.getFirst().price());
        show.setTicketTypeStatus(TicketTypeStatus.SOLD_OUT);
        assertTrue(controller.windows("test", ids).isEmpty());
    }
}
