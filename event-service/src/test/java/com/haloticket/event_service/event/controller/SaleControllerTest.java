package com.haloticket.event_service.event.controller;

import com.haloticket.event_service.event.repository.SaleReminderRepository;
import com.haloticket.event_service.event.service.SaleCatalog;
import com.haloticket.event_service.event.service.SaleWindow;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import com.haloticket.event_service.shared.authz.CallerIds;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SaleControllerTest {
    private final SaleCatalog catalog = mock(SaleCatalog.class);
    private final SaleReminderRepository reminders = mock(SaleReminderRepository.class);
    private final CallerIds callers = mock(CallerIds.class);
    private final SaleController controller = new SaleController(catalog, reminders, callers);
    private final String user = "Bearer test";

    @Test void subscriptionAndCancellationUseTheUserServiceId() {
        when(callers.userId(user)).thenReturn("u1");
        Instant opening = Instant.now().plusSeconds(500);
        when(catalog.lookup(List.of("e1"))).thenReturn(List.of(
            new SaleWindow("e1","Live",null,null,null,opening,null,null,false,opening)));
        assertTrue(controller.subscribe("e1",user));
        verify(reminders).subscribe(eq("e1:u1"),eq("e1"),eq("u1"),eq(opening),any());
        when(reminders.existsById("e1:u1")).thenReturn(true);
        assertTrue(controller.subscribed("e1",user));
        assertFalse(controller.cancel("e1",user));
        verify(reminders).deleteById("e1:u1");
    }

    @Test void unavailableEventCannotBeSubscribed() {
        when(catalog.lookup(List.of("e1"))).thenReturn(List.of());
        assertEquals(409,assertThrows(ResponseStatusException.class,
            () -> controller.subscribe("e1",user)).getStatusCode().value());
        verifyNoInteractions(reminders);
    }
}
