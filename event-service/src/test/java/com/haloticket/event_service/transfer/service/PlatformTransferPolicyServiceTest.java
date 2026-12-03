package com.haloticket.event_service.transfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.service.EventNotificationSupport;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse.Update;
import com.haloticket.event_service.transfer.entity.PlatformTransferPolicy;
import com.haloticket.event_service.transfer.entity.TransferPolicyAudit;
import com.haloticket.event_service.transfer.entity.TransferPolicyOutboxEvent;
import com.haloticket.event_service.transfer.repository.PlatformTransferPolicyRepository;
import com.haloticket.event_service.transfer.repository.TransferPolicyAuditRepository;
import com.haloticket.event_service.transfer.repository.TransferPolicyOutboxRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PlatformTransferPolicyServiceTest {
    private final PlatformTransferPolicyRepository repository = mock(PlatformTransferPolicyRepository.class);
    private final TransferPolicyAuditRepository audits = mock(TransferPolicyAuditRepository.class);
    private final TransferPolicyOutboxRepository outbox = mock(TransferPolicyOutboxRepository.class);
    private final EventAccessService access = mock(EventAccessService.class);
    private final EventRepository events = mock(EventRepository.class);
    private final StaffAssignmentRepository assignments = mock(StaffAssignmentRepository.class);
    private final EventNotificationSupport notifications = mock(EventNotificationSupport.class);
    private final TransferPolicySupport support = new TransferPolicySupport(
            null, null, audits, outbox, new ObjectMapper().findAndRegisterModules());
    private final PlatformTransferPolicyService service = new PlatformTransferPolicyService(
            repository, support, access, events, assignments, notifications);

    @Test
    void validatesPlatformLimitsForEnabledEventPolicies() {
        PlatformTransferPolicy policy = new PlatformTransferPolicy();
        policy.setMinResalePercent(new BigDecimal("80"));
        policy.setMaxResalePercent(new BigDecimal("120"));
        policy.setMaxServiceFeePercent(new BigDecimal("5"));
        policy.setMaxGiftCount(3);
        policy.setRequireGiftEkyc(true);
        when(repository.findById(1)).thenReturn(Optional.of(policy));

        service.requireResaleAllowed(true, new BigDecimal("90"), new BigDecimal("110"), new BigDecimal("3"), false);
        service.requireGiftAllowed(true, true, 2, false);
        assertThatThrownBy(() -> service.requireResaleAllowed(true, new BigDecimal("70"),
                new BigDecimal("110"), new BigDecimal("3"), false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("PLATFORM_RESALE_POLICY_VIOLATION");
        assertThatThrownBy(() -> service.requireGiftAllowed(true, true, 0, false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("PLATFORM_GIFT_POLICY_VIOLATION");
        assertThatThrownBy(() -> service.requireGiftAllowed(false, false, 2, false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("PLATFORM_GIFT_POLICY_VIOLATION");
        service.requireGiftAllowed(false, false, 0, true);
    }

    @Test
    void rejectsStaleAdminUpdatesBeforeWritingAudit() {
        PlatformTransferPolicy policy = new PlatformTransferPolicy();
        policy.setVersion(2L);
        when(repository.lockCurrent()).thenReturn(policy);

        assertThatThrownBy(() -> service.update(update(1), "Bearer admin"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("POLICY_CHANGED");
        verifyNoInteractions(audits, outbox);
    }

    @Test
    void writesNewVersionAuditAndReturnsEditor() {
        PlatformTransferPolicy policy = new PlatformTransferPolicy();
        policy.setVersion(2L);
        when(repository.lockCurrent()).thenReturn(policy);
        when(access.actor("Bearer admin")).thenReturn("admin-id");
        when(repository.findAffectedResaleEvents(true, new BigDecimal("80"), new BigDecimal("120"), new BigDecimal("5")))
                .thenReturn(Set.of("event-id"));
        when(events.findAllById(Set.of("event-id"))).thenReturn(List.of(Event.builder()
                .id("event-id").title("Festival").primaryOrganizerId("org-id")
                .organizers(List.of(EventOrganizer.builder().id("org-id").userId("owner-id").build())).build()));
        when(repository.saveAndFlush(any(PlatformTransferPolicy.class))).thenAnswer(invocation -> {
            policy.setVersion(3L);
            return policy;
        });

        var response = service.update(update(2), "Bearer admin");

        assertThat(response.version()).isEqualTo(3);
        assertThat(response.updatedBy()).isEqualTo("admin-id");
        var audit = ArgumentCaptor.forClass(TransferPolicyAudit.class);
        verify(audits).save(audit.capture());
        assertThat(audit.getValue().getVersion()).isEqualTo(3);
        assertThat(audit.getValue().getBeforeJson()).contains("\"version\":2");
        assertThat(audit.getValue().getAfterJson()).contains("\"maxGiftCount\":3");
        verify(notifications).publish(eq("owner-id"), eq("EVENT_TRANSFER_POLICY_CHANGED"), any(), any(), any());
        var messages = ArgumentCaptor.forClass(TransferPolicyOutboxEvent.class);
        verify(outbox).save(messages.capture());
        assertThat(messages.getValue().getEventId()).isEqualTo("PLATFORM");
        assertThat(messages.getValue().getPayload()).contains("\"affectedResaleEventIds\":[\"event-id\"]");
    }

    private Update update(long version) {
        return new Update(version, true, new BigDecimal("80"), new BigDecimal("120"), new BigDecimal("5"), true, true, 3);
    }
}
