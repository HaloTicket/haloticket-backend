package com.haloticket.event_service.analytics.service;

import com.haloticket.event_service.analytics.dto.AdminAnalyticsReportDtos.*;
import com.haloticket.event_service.catalogconfig.entity.EventCategory;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.shared.client.*;
import com.haloticket.event_service.shared.client.BookingInternalServiceClient.AdminOrderItemRow;
import com.haloticket.event_service.shared.client.BookingInternalServiceClient.AdminOrderReportRow;
import com.haloticket.event_service.shared.client.BookingInternalServiceClient.PaidItemReportRow;
import com.haloticket.event_service.shared.client.PaymentReportClient.*;
import com.haloticket.event_service.shared.client.TicketAdminReportClient.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminAnalyticsReportServiceTest {
    @Mock EventRepository events;
    @Mock PaymentReportClient payments;
    @Mock BookingInternalServiceClient bookings;
    @Mock TicketAdminReportClient ticketReports;
    @InjectMocks AdminAnalyticsReportService service;

    @Test
    void revenueTabComputesRealRefundsAndLeavesUnreconciledFeeNull() {
        EventCategory music = EventCategory.builder().id("cat-music").name("Nhạc sống").build();
        Event reconciled = Event.builder().id("ev-1").title("Live Show").category(music)
                .eventStatus(EventStatus.LIVE).organizers(List.of()).build();
        Event unreconciled = Event.builder().id("ev-2").title("Acoustic").category(music)
                .eventStatus(EventStatus.APPROVED).organizers(List.of()).build();
        when(events.findAllForAdminReport()).thenReturn(List.of(reconciled, unreconciled));
        when(payments.getFinancialReport(eq("Bearer admin"), any(), any())).thenReturn(new FinancialReportResponse(
                List.of(
                        new FinancialPaymentItem("b-1", "p-1", Instant.parse("2026-09-02T01:00:00Z"), new BigDecimal("1000000"), "VNPAY", "SUCCESS"),
                        new FinancialPaymentItem("b-2", "p-2", Instant.parse("2026-09-02T02:00:00Z"), new BigDecimal("500000"), "MOMO", "SUCCESS")),
                List.of(
                        new RefundFactItem("r-1", "p-1", "b-1", new BigDecimal("200000"), Instant.parse("2026-09-02T04:00:00Z"))),
                List.of(
                        new ReconciliationItem("ev-1", 1_000_000L, 50_000L, 200_000L, 0L, Instant.parse("2026-09-03T01:00:00Z"))),
                0, 0));
        when(bookings.getReportFacts(eq("Bearer admin"), anyList())).thenReturn(List.of(
                new ReportBookingFact("b-1", "ev-1", 2, "REFUNDED"),
                new ReportBookingFact("b-2", "ev-2", 1, "PAID")));

        RevenueReportResponse res = service.revenue("Bearer admin", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-02"),
                null, null, null, null, null, "grossRevenue", "desc", 1, 10, false);

        assertThat(res.summary().grossRevenue()).isEqualByComparingTo("1500000");
        assertThat(res.summary().refundAmount()).isEqualByComparingTo("200000");
        assertThat(res.summary().netRevenue()).isEqualByComparingTo("1300000");
        assertThat(res.summary().platformFee()).isEqualByComparingTo("50000");
        assertThat(res.summary().reconciledEventCount()).isEqualTo(1);
        assertThat(res.rows()).hasSize(2);
        RevenueEventRow row1 = res.rows().stream().filter(r -> r.eventId().equals("ev-1")).findFirst().orElseThrow();
        RevenueEventRow row2 = res.rows().stream().filter(r -> r.eventId().equals("ev-2")).findFirst().orElseThrow();
        assertThat(row1.platformFee()).isEqualTo(50_000L);
        assertThat(row1.reconciliationStatus()).isEqualTo("RECONCILED");
        assertThat(row2.platformFee()).isNull();
        assertThat(row2.reconciliationStatus()).isEqualTo("UNRECONCILED");
    }

    @Test
    void ticketsTabSeparatesMetricsAndNeverMergesSameNamedTiersAcrossEvents() {
        Event ev1 = Event.builder().id("ev-1").title("Concert A").eventStatus(EventStatus.LIVE).organizers(List.of()).build();
        Event ev2 = Event.builder().id("ev-2").title("Concert B").eventStatus(EventStatus.APPROVED).organizers(List.of()).build();
        when(events.findAllForAdminReport()).thenReturn(List.of(ev1, ev2));
        when(ticketReports.getInventory()).thenReturn(new InventoryReportResponse(Instant.now(), List.of(
                new TicketTypeInventoryRow("tt-1", "ev-1", null, "VIP", 500000, false, 100, 18, 2, 16, 82, 3, true, false, "ACTIVE"),
                new TicketTypeInventoryRow("tt-2", "ev-2", null, "VIP", 700000, false, 50, 40, 0, 40, 10, 0, true, false, "ACTIVE"))));
        when(bookings.getAdminPaidItems(eq("Bearer admin"), any(), any())).thenReturn(List.of(
                new PaidItemReportRow("b-1", "ev-1", "tt-1", 5, 500000, Instant.parse("2026-09-02T03:00:00Z")),
                new PaidItemReportRow("b-2", "ev-2", "tt-2", 2, 700000, Instant.parse("2026-09-02T04:00:00Z"))));

        TicketsReportResponse res = service.tickets("Bearer admin", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-02"),
                null, null, null, null, null, null, "soldQuantity", "desc", 1, 10, false);

        assertThat(res.summary().openedTickets()).isEqualTo(150);
        assertThat(res.summary().soldTickets()).isEqualTo(92);
        assertThat(res.summary().periodSoldTickets()).isEqualTo(7);
        assertThat(res.summary().heldTickets()).isEqualTo(2);
        assertThat(res.summary().availableTickets()).isEqualTo(56);
        assertThat(res.summary().revokedTickets()).isEqualTo(3);
        assertThat(res.rows()).hasSize(2);
        assertThat(res.rows()).extracting(TicketSalesRow::ticketTypeId).containsExactly("tt-1", "tt-2");
    }

    @Test
    void ordersTabSeparatesStatusesWithoutDoubleCounting() {
        Event ev1 = Event.builder().id("ev-1").title("Show").eventStatus(EventStatus.LIVE).organizers(List.of()).build();
        when(events.findAllForAdminReport()).thenReturn(List.of(ev1));
        when(bookings.getAdminOrderReport(eq("Bearer admin"), any(), any())).thenReturn(List.of(
                new AdminOrderReportRow("b-1", "HALO-1", "ev-1", null, "An", "an@test.vn", "PAID", 200000, 2, "VNPAY",
                        Instant.parse("2026-09-02T01:00:00Z"), Instant.parse("2026-09-02T01:02:00Z"), List.of(new AdminOrderItemRow("tt-1", 2, 100000))),
                new AdminOrderReportRow("b-2", "HALO-2", "ev-1", null, "Bình", "binh@test.vn", "PENDING", 100000, 1, "MOMO",
                        Instant.parse("2026-09-02T02:00:00Z"), Instant.parse("2026-09-02T02:00:00Z"), List.of()),
                new AdminOrderReportRow("b-3", "HALO-3", "ev-1", null, "Chi", "chi@test.vn", "REFUNDED", 150000, 1, "VNPAY",
                        Instant.parse("2026-09-02T03:00:00Z"), Instant.parse("2026-09-02T04:00:00Z"), List.of())));

        OrdersReportResponse res = service.orders("Bearer admin", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-02"),
                null, null, null, null, null, null, null, "createdAt", "desc", 1, 10, false);

        assertThat(res.summary().totalOrders()).isEqualTo(3);
        assertThat(res.summary().paidOrders()).isEqualTo(1);
        assertThat(res.summary().pendingOrders()).isEqualTo(1);
        assertThat(res.summary().cancelledOrRefundedOrders()).isEqualTo(1);
        assertThat(res.summary().refundedOrders()).isEqualTo(1);
    }

    @Test
    void checkinTabExcludesUpcomingEventsByDefaultAndComputesHourlyTimelineWhenSingleEventSelected() {
        Event live = Event.builder().id("ev-live").title("Started Show")
                .eventStatus(EventStatus.LIVE).startTime(LocalDateTime.now().minusHours(2)).organizers(List.of()).build();
        Event upcoming = Event.builder().id("ev-future").title("Next Month Show")
                .eventStatus(EventStatus.APPROVED).startTime(LocalDateTime.now().plusDays(15)).organizers(List.of()).build();
        when(events.findAllForAdminReport()).thenReturn(List.of(live, upcoming));
        when(events.findByIdInWithShowtimes(anyCollection())).thenReturn(List.of(
                Event.builder().id("ev-live").showtimes(List.of(EventShowtime.builder().id("st-1").name("Đêm 1").startTime(LocalDateTime.now().minusHours(2)).endTime(LocalDateTime.now().plusHours(2)).build())).build(),
                Event.builder().id("ev-future").showtimes(List.of()).build()));
        when(ticketReports.getCheckinReportData(any(), any())).thenReturn(new CheckinReportDataResponse(
                Instant.now(),
                List.of(
                        new TicketEligibilityRow("ev-live", "st-1", "tt-1", "GA", "VALID", 20),
                        new TicketEligibilityRow("ev-live", "st-1", "tt-1", "GA", "USED", 30),
                        new TicketEligibilityRow("ev-future", null, "tt-2", "VIP", "VALID", 100)),
                List.of(new ValidCheckinCountRow("ev-live", "st-1", "tt-1", 30)),
                List.of(new CheckinTimestampRow("ev-live", "st-1", "tk-1", "tt-1", "GA", Instant.parse("2026-09-02T11:15:00Z"), "Gate A")),
                List.of(),
                List.of(),
                false));

        CheckinReportResponse defaultRes = service.checkin("Bearer admin", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-02"),
                null, null, null, null, null, false, "checkinRate", "desc", 1, 10, false);

        assertThat(defaultRes.hasFailedScanLogs()).isFalse();
        assertThat(defaultRes.summary().eligibleTickets()).isEqualTo(50);
        assertThat(defaultRes.summary().checkedInTickets()).isEqualTo(30);
        assertThat(defaultRes.summary().notCheckedInTickets()).isEqualTo(20);
        assertThat(defaultRes.summary().checkinRate()).isEqualTo(60.0);
        assertThat(defaultRes.summary().excludedUpcomingEvents()).isEqualTo(1);
        assertThat(defaultRes.timelineGranularity()).isEqualTo("day");

        CheckinReportResponse singleEventRes = service.checkin("Bearer admin", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-02"),
                null, null, "ev-live", null, null, false, "checkinRate", "desc", 1, 10, false);
        assertThat(singleEventRes.timelineGranularity()).isEqualTo("hour");
    }
}
