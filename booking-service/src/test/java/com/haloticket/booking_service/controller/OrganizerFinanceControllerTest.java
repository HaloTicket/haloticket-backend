package com.haloticket.booking_service.controller;

import com.haloticket.booking_service.client.EventServiceClient;
import com.haloticket.booking_service.dto.response.EventResponse;
import com.haloticket.booking_service.repository.BookingRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OrganizerFinanceControllerTest {
    private final BookingRepository bookings = mock(BookingRepository.class);
    private final EventServiceClient events = mock(EventServiceClient.class);
    private final OrganizerFinanceController controller = new OrganizerFinanceController(bookings, events);

    private EventResponse event(String id) {
        var event = mock(EventResponse.class);
        when(event.getId()).thenReturn(id);
        return event;
    }

    @Test
    void checksOwnershipOnceAndKeepsEmptyEvents() {
        var owned = List.of(event("a"), event("b"));
        when(events.getMyEvents("auth")).thenReturn(owned);
        var row = mock(BookingRepository.EventFinanceFact.class);
        when(row.getEventId()).thenReturn("b");
        when(row.getBookingId()).thenReturn("order");
        var ids = List.of("a", "b");
        when(bookings.findPaidFinanceFactsByEventIds(ids)).thenReturn(List.of(row));
        var result = controller.financeFacts(ids, "auth").getBody();
        assertThat(result).hasSize(2);
        assertThat(result.get(0).paidBookingIds()).isEmpty();
        assertThat(result.get(1).paidBookingIds()).containsExactly("order");
        verify(events).getMyEvents("auth");
        verify(bookings).findPaidFinanceFactsByEventIds(ids);
    }

    @Test
    void rejectsWholeBatchBeforeQueryingBookings() {
        var owned = List.of(event("a"));
        when(events.getMyEvents("auth")).thenReturn(owned);
        assertThat(controller.financeFacts(List.of("a", "other"), "auth").getStatusCode().value()).isEqualTo(404);
        assertThat(controller.financeFacts(List.of("a", "a"), "auth").getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(bookings);
    }
}
