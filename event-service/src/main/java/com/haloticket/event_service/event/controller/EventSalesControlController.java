package com.haloticket.event_service.event.controller;

import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.shared.authz.EventAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;

@RestController
@RequestMapping("/api/events/{id}/sales")
@RequiredArgsConstructor
public class EventSalesControlController {
    private final EventRepository events;
    private final EventOrganizerRepository organizers;
    private final EventAccessService access;

    @PostMapping("/resume")
    @Transactional
    public void resume(@PathVariable String id) {
        access.requirePlatformAdmin();
        var event = events.findByIdForUpdate(id).filter(value -> value.getDraftDeletedAt() == null)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        String organizerId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        if (organizerId == null || event.getEventStatus() != EventStatus.APPROVED && event.getEventStatus() != EventStatus.LIVE
                || event.getEndTime() != null && !LocalDateTime.now().isBefore(event.getEndTime())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_SALES_RESUME_NOT_ALLOWED");
        }
        var organizer = organizers.findByIdForUpdate(organizerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
        OrganizerOperationalStatus.requireOperational(organizer);
        if (organizer.getStatus() == com.haloticket.event_service.event.model.EventOrganizerStatus.REVOKED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_SALES_RESUME_NOT_ALLOWED");
        }
        if (OrganizerOperationalStatus.salesPaused(event, organizer)) event.setSalesAuthorizedAt(Instant.now());
    }
}
