package com.haloticket.event_service.organizer.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Objects;

public final class OrganizerOperationalStatus {
    private OrganizerOperationalStatus() {}

    public static EventOrganizer primaryOrganizer(Event event) {
        String id = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        if (id == null || event.getOrganizers() == null) return null;
        return event.getOrganizers().stream().filter(o -> Objects.equals(id, o.getId())).findFirst().orElse(null);
    }

    public static boolean suspended(EventOrganizer organizer) {
        return organizer != null && organizer.getStatus() == EventOrganizerStatus.SUSPENDED;
    }

    public static void requireOperational(EventOrganizer organizer) {
        if (suspended(organizer)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_SUSPENDED");
        }
    }

    public static boolean salesPaused(Event event, EventOrganizer organizer) {
        if (organizer == null) return false;
        if (suspended(organizer)) return true;
        var suspendedAt = organizer.getLastSuspendedAt();
        return suspendedAt != null && (event.getSalesAuthorizedAt() == null
                || !event.getSalesAuthorizedAt().isAfter(suspendedAt));
    }

    public static String salesStatus(Event event, EventOrganizer organizer, LocalDateTime now) {
        EventStatus status = event.getEventStatus();
        if (status == EventStatus.CANCELLED || status == EventStatus.COMPLETED
                || event.getEndTime() != null && !now.isBefore(event.getEndTime())) return "CLOSED";
        if (status != EventStatus.APPROVED && status != EventStatus.LIVE) return "NOT_ON_SALE";
        if (salesPaused(event, organizer)) return "PAUSED";
        boolean showOnSale = event.getShowtimes() != null && event.getShowtimes().stream()
                .anyMatch(show -> inSaleWindow(now, show.getSaleStartTime(), show.getSaleEndTime()));
        if (showOnSale || inSaleWindow(now, event.getSaleStartTime(), event.getSaleEndTime())
                || status == EventStatus.LIVE && event.getSaleStartTime() == null && event.getSaleEndTime() == null) {
            return "ON_SALE";
        }
        return "NOT_ON_SALE";
    }

    private static boolean inSaleWindow(LocalDateTime now, LocalDateTime from, LocalDateTime until) {
        return from != null && !now.isBefore(from) && (until == null || now.isBefore(until));
    }
}
