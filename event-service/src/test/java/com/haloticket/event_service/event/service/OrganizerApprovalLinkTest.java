package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrganizerApprovalLinkTest {
    final EventOrganizerRepository orgs = mock(EventOrganizerRepository.class);
    final OrganizerMemberRepository members = mock(OrganizerMemberRepository.class);
    final EventCatalogWriter writer = new EventCatalogWriter(null, null, orgs, null, members, null, null, null, null);
    final Event event = Event.builder().registerNewOrganizer(true).createdBy("owner").isPrivate(true)
            .draftOrganizerName("  Nhà Hát ").draftOrganizerInfo("new").build();
    final EventOrganizer org = EventOrganizer.builder().id("org").userId("owner").name("Nhà Hát")
            .status(EventOrganizerStatus.ACTIVE).build();

    OrganizerApprovalLinkTest() {
        when(orgs.findByNameForApproval("nhà hát")).thenReturn(List.of(org));
    }

    @Test void linksWithoutChangingProfileOrPrivacy() {
        assertFalse(writer.approveOrganizerApplication(event));
        assertEquals("org", event.getPrimaryOrganizerId());
        assertEquals(List.of(org), event.getOrganizers());
        assertFalse(event.getRegisterNewOrganizer());
        assertNull(event.getDraftOrganizerName());
        assertTrue(event.getIsPrivate());
        verify(orgs, never()).saveAndFlush(any());
        verify(members, never()).save(any());
    }

    @Test void blocksOtherOwner() {
        org.setUserId("other");
        conflict("ORGANIZER_NAME_ALREADY_EXISTS");
    }

    @Test void blocksSuspended() {
        org.setStatus(EventOrganizerStatus.SUSPENDED);
        conflict("ORGANIZER_SUSPENDED");
    }

    @Test void blocksAmbiguousNames() {
        when(orgs.findByNameForApproval("nhà hát")).thenReturn(List.of(org, org));
        conflict("ORGANIZER_NAME_AMBIGUOUS");
    }

    void conflict(String reason) {
        var error = assertThrows(ResponseStatusException.class, () -> writer.approveOrganizerApplication(event));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(reason, error.getReason());
        assertNull(event.getPrimaryOrganizerId());
    }
}
