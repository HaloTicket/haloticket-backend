package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.shared.client.TicketServiceClient.SaleTier;
import java.time.*;
import java.util.*;

public record SaleWindow(String id, String title, String bannerUrl, String thumbnailUrl, String locationName,
                         Instant opensAt, Instant startsAt, Double minPrice, boolean open, Instant nextChange) {
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    static boolean eligible(Event e) {
        return !Boolean.TRUE.equals(e.getIsPrivate()) && e.getEventApprovalStatus() == EventApprovalStatus.APPROVED
            && (e.getEventStatus() == EventStatus.APPROVED || e.getEventStatus() == EventStatus.LIVE)
            && !OrganizerOperationalStatus.salesPaused(e, OrganizerOperationalStatus.primaryOrganizer(e));
    }

    // Show dates are wall-clock times in Vietnam. Only UTC instants cross the public API.
    private static Instant instant(LocalDateTime date) {
        return date == null ? null : date.atZone(ZONE).toInstant();
    }

    private static Instant earlier(Instant a, Instant b) {
        return a == null || b != null && b.isBefore(a) ? b : a;
    }

    static SaleWindow resolve(Event e, List<SaleTier> tiers, Instant now) {
        if (!eligible(e)) return null;
        Instant upcoming = null, latest = null, performance = null, next = null;
        Double price = null;
        List<EventShowtime> shows = e.getShowtimes();
        if (shows == null || shows.isEmpty()) shows = Collections.singletonList(null);
        for (var show : shows) {
            var start = instant(show == null ? e.getStartTime() : show.getStartTime());
            var end = earlier(instant(e.getEndTime()), show == null ? null : instant(show.getEndTime()));
            var from = instant(show != null && show.getSaleStartTime() != null ? show.getSaleStartTime() : e.getSaleStartTime());
            var until = instant(show != null && show.getSaleEndTime() != null ? show.getSaleEndTime() : e.getSaleEndTime());
            for (var tier : tiers) {
                if (tier.available() <= 0 || tier.price() == null || tier.price() < 0) continue;
                if (tier.showtimeId() != null && (show == null || !tier.showtimeId().equals(show.getId()))) continue;
                Instant opens = instant(tier.startSaleDate());
                if (opens == null || from != null && from.isAfter(opens)) opens = from;
                Instant closes = earlier(end, earlier(until, instant(tier.endSaleDate())));
                if (closes != null && (!now.isBefore(closes) || opens != null && !opens.isBefore(closes))) continue;
                if (opens != null && now.isBefore(opens)) {
                    upcoming = earlier(upcoming, opens);
                    next = earlier(next, opens);
                } else {
                    price = price == null ? tier.price() : Math.min(price, tier.price());
                    if (latest == null || opens != null && opens.isAfter(latest)) latest = opens;
                    performance = earlier(performance, start);
                    next = earlier(next, closes);
                }
            }
        }
        if (price == null && upcoming == null) return null;
        return new SaleWindow(e.getId(), e.getTitle(), e.getBannerUrl(), e.getThumbnailUrl(),
            e.getLocationName() == null ? e.getAddress() : e.getLocationName(),
            price == null ? upcoming : latest, performance, price, price != null, next);
    }
}
