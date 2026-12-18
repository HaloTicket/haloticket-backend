package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.*;
import com.haloticket.event_service.event.model.*;
import com.haloticket.event_service.shared.client.TicketServiceClient.SaleTier;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import org.springframework.test.util.ReflectionTestUtils;

class SaleWindowTest {
    final Instant now = Instant.parse("2026-12-18T01:00:00Z");
    final LocalDateTime local = LocalDateTime.of(2026,12,18,8,0);
    final Event event = Event.builder().id("event").eventStatus(EventStatus.APPROVED)
        .eventApprovalStatus(EventApprovalStatus.APPROVED).isPrivate(false)
        .showtimes(List.of(EventShowtime.builder().id("show").startTime(local.plusDays(20))
            .saleStartTime(local.minusDays(10)).saleEndTime(local.plusDays(15)).build())).build();

    SaleTier tier(int days, int stock, double price) {
        return new SaleTier("event","show",local.plusDays(days),null,price,stock);
    }

    @Test void feedRanksBySaleTimeAndExcludesOldOpenings() {
        var events = mock(EventRepository.class);
        var tickets = mock(TicketServiceClient.class);
        var catalog = new SaleCatalog(events, tickets);
        ReflectionTestUtils.setField(catalog, "recentDays", 7);
        var ids = List.of("old","later","recent","soon","newest");
        var list = ids.stream().map(id -> Event.builder().id(id).eventStatus(EventStatus.LIVE)
            .eventApprovalStatus(EventApprovalStatus.APPROVED).build()).toList();
        var time = LocalDateTime.now(SaleWindow.ZONE);
        when(events.findSaleCandidates(any())).thenReturn(list);
        when(tickets.saleWindows(ids)).thenReturn(List.of(
            new SaleTier("recent",null,time.minusDays(4),null,300d,1),
            new SaleTier("recent",null,time.minusDays(3),null,100d,1),
            new SaleTier("soon",null,time.plusHours(1),null,400d,1),
            new SaleTier("later",null,time.plusHours(5),null,500d,1),
            new SaleTier("newest",null,time.minusHours(1),null,200d,1),
            new SaleTier("old",null,time.minusDays(8),null,100d,1)));
        var feed = catalog.feed();
        assertEquals(List.of("soon","later"),feed.upcoming().stream().map(SaleWindow::id).toList());
        assertEquals(List.of("newest","recent"),feed.recent().stream().map(SaleWindow::id).toList());
        assertEquals(feed.upcoming().getFirst().opensAt(),feed.refreshAt());
    }

    @Test void hidingAnUpcomingCardPreservesItsDetailAndRecentOpening() {
        var events = mock(EventRepository.class);
        var tickets = mock(TicketServiceClient.class);
        var catalog = new SaleCatalog(events, tickets);
        ReflectionTestUtils.setField(catalog, "hiddenUpcomingIds", java.util.Set.of("hidden"));
        var hidden = Event.builder().id("hidden").eventStatus(EventStatus.LIVE)
            .eventApprovalStatus(EventApprovalStatus.APPROVED).build();
        var ids = List.of("hidden");
        var time = LocalDateTime.now(SaleWindow.ZONE);
        when(events.findSaleCandidates(any())).thenReturn(List.of(hidden));
        when(events.findByIdInWithShowtimes(ids)).thenReturn(List.of(hidden));
        when(tickets.saleWindows(ids)).thenReturn(List.of(new SaleTier("hidden", null, time.plusHours(1), null, 100d, 1)));

        var feed = catalog.feed();
        assertTrue(feed.upcoming().isEmpty());
        var detail = catalog.lookup(ids).getFirst();
        assertFalse(detail.open());
        assertEquals(detail.opensAt(), feed.refreshAt());

        when(tickets.saleWindows(ids)).thenReturn(List.of(new SaleTier("hidden", null, time.minusHours(1), null, 100d, 1)));
        assertEquals("hidden", catalog.feed().recent().getFirst().id());
    }

    @Test void nextOpeningUsesVietnamTimeAndEarliestEligibleTier() {
        var item = SaleWindow.resolve(event,List.of(tier(3,2,200),tier(1,1,100),tier(-1,0,50)),now);
        assertFalse(item.open());
        assertEquals(now.plus(Duration.ofDays(1)),item.opensAt());
        assertTrue(SaleWindow.resolve(event,List.of(tier(1,2,20)),now.plus(Duration.ofDays(1))).open());
    }

    @Test void liveTierWinsAndOnlyLivePricesCount() {
        var item = SaleWindow.resolve(event,List.of(tier(-8,3,150),tier(-2,1,200),tier(2,2,50)),now);
        assertTrue(item.open());
        assertEquals(150d,item.minPrice());
        assertEquals(now.minus(Duration.ofDays(2)),item.opensAt());
    }

    @Test void excludesHiddenCancelledExpiredAndSoldOut() {
        var tiers = List.of(tier(1,1,20));
        assertNull(SaleWindow.resolve(event,List.of(tier(-2,0,20)),now));
        assertNull(SaleWindow.resolve(event,tiers,now.plus(Duration.ofDays(16))));
        event.setIsPrivate(true);
        assertNull(SaleWindow.resolve(event,tiers,now));
        event.setIsPrivate(false);
        event.setEventStatus(EventStatus.CANCELLED);
        assertNull(SaleWindow.resolve(event,tiers,now));
    }
}
