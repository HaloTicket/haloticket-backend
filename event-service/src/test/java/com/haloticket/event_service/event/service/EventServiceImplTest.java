package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.catalogconfig.repository.EventCategoryRepository;
import com.haloticket.event_service.event.dto.EventCreateRequest;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.repository.SearchLogRepository;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.PaymentServiceClient;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EventServiceImplTest {
    @Mock EventRepository eventRepository;
    @Mock EventCategoryRepository categoryRepository;
    @Mock EventOrganizerRepository organizerRepository;
    @Mock SearchLogRepository searchLogRepository;
    @Mock TicketServiceClient ticketClient;
    @Mock PaymentServiceClient paymentClient;
    @Mock UserServiceClient userClient;
    @Mock UserInternalServiceClient userInternalClient;
    @Mock StaffAssignmentRepository staffAssignmentRepository;
    @Mock EventCatalogWriter catalogWriter;
    @Mock TicketSyncService ticketSyncService;

    EventServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new EventServiceImpl(
                eventRepository, categoryRepository, organizerRepository, searchLogRepository,
                ticketClient, paymentClient, userClient, userInternalClient,
                staffAssignmentRepository, catalogWriter, ticketSyncService, new ObjectMapper());
    }

    @Test
    void createEventRejectsUnverifiedOrganizerBeforeWritingAnything() {
        EventCreateRequest request = new EventCreateRequest();
        request.setUserId("spoofed-user");
        when(userClient.getOrganizerEligibility("Bearer token"))
                .thenReturn(new OrganizerEligibilityResponse(false, "real-user", null, "EKYC_NOT_STARTED"));

        assertThatThrownBy(() -> service.createEvent(request, "Bearer token"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("EKYC_REQUIRED");

        verify(eventRepository, never()).save(org.mockito.ArgumentMatchers.any());
        verify(organizerRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }
}
