package com.haloticket.event_service.analytics.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Tập DTO phản hồi cho 6 tab của module Báo cáo & thống kê quản trị. */
public final class AdminAnalyticsReportDtos {
    private AdminAnalyticsReportDtos() {}

    public record Option(String id, String name) {}
    public record DependentOption(String id, String name, String eventId) {}

    public record CommonOptions(
            List<Option> categories,
            List<Option> organizers,
            List<String> statuses,
            List<Option> events,
            List<String> locations,
            List<String> paymentMethods,
            List<DependentOption> ticketTypes,
            List<DependentOption> showtimes,
            List<String> gates) {}

    // 1. Tổng quan
    public record OverviewSummary(BigDecimal revenue, long orders, long tickets, long eventsWithSales) {}
    public record OverviewTimelinePoint(LocalDate date, BigDecimal revenue, long orders, long tickets) {}
    public record TopEventMetric(String eventId, String title, BigDecimal revenue, long orders, long tickets) {}
    public record OverviewEventRow(
            String eventId,
            String title,
            String thumbnailUrl,
            String organizer,
            String category,
            String locationName,
            String city,
            LocalDateTime startTime,
            LocalDateTime endTime,
            String status,
            long orders,
            long tickets,
            BigDecimal revenue) {}

    public record OverviewReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            String completeness,
            List<String> warnings,
            OverviewSummary summary,
            OverviewSummary previous,
            List<OverviewTimelinePoint> timeline,
            List<TopEventMetric> topEvents,
            List<OverviewEventRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}

    // 2. Doanh thu
    public record RevenueSummary(
            BigDecimal grossRevenue,
            BigDecimal refundAmount,
            BigDecimal netRevenue,
            BigDecimal platformFee,
            int reconciledEventCount,
            int totalScopedEvents) {}

    public record RevenueTimelinePoint(
            LocalDate date,
            BigDecimal grossRevenue,
            BigDecimal refundAmount,
            BigDecimal netRevenue) {}

    public record CategoryRevenueShare(
            String categoryId,
            String categoryName,
            BigDecimal grossRevenue,
            BigDecimal netRevenue,
            double sharePercent) {}

    public record RevenueEventRow(
            String eventId,
            String title,
            String thumbnailUrl,
            String category,
            String organizer,
            String status,
            BigDecimal grossRevenue,
            BigDecimal refundAmount,
            BigDecimal netRevenue,
            Long platformFee,
            Long organizerPayable,
            String reconciliationStatus) {}

    public record RevenueReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            String completeness,
            List<String> warnings,
            RevenueSummary summary,
            RevenueSummary previous,
            List<RevenueTimelinePoint> timeline,
            List<CategoryRevenueShare> byCategory,
            List<RevenueEventRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}

    // 3. Bán vé
    public record TicketsSummary(
            long openedTickets,
            long soldTickets,
            long periodSoldTickets,
            long previousPeriodSoldTickets,
            long heldTickets,
            long availableTickets,
            long issuedTickets,
            long revokedTickets,
            Double salesRate) {}

    public record TicketTimelinePoint(
            LocalDate date,
            long ticketsSold,
            Map<String, Long> byTicketType) {}

    public record TicketTypeLegendItem(String ticketTypeId, String name, String eventId, String eventTitle) {}

    public record EventTicketPerformance(
            String eventId,
            String title,
            long openedTickets,
            long soldTickets,
            long availableTickets,
            Double salesRate) {}

    public record TicketSalesRow(
            String ticketTypeId,
            String eventId,
            String showtimeId,
            String eventTitle,
            String eventThumbnail,
            String category,
            String organizer,
            String tierName,
            double price,
            long openedQuantity,
            long soldQuantity,
            long periodSoldQuantity,
            int heldQuantity,
            int availableQuantity,
            long revokedQuantity,
            Double salesRate,
            boolean initialQuantityKnown,
            boolean hasStockDiscrepancy) {}

    public record TicketsReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            Instant snapshotAt,
            String completeness,
            List<String> warnings,
            TicketsSummary summary,
            List<TicketTimelinePoint> timeline,
            List<TicketTypeLegendItem> ticketTypeLegend,
            List<EventTicketPerformance> byEvent,
            List<TicketSalesRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}

    // 4. Đơn hàng
    public record OrdersSummary(
            long totalOrders,
            long paidOrders,
            long pendingOrders,
            long cancelledOrRefundedOrders,
            long cancelledOrders,
            long expiredOrders,
            long refundedOrders) {}

    public record OrdersTimelinePoint(
            LocalDate date,
            long paid,
            long pending,
            long cancelled,
            long expired,
            long refunded) {}

    public record OrderStatusDistribution(String status, long count, double sharePercent) {}
    public record PaymentMethodDistribution(String method, long count, double amount, double sharePercent) {}

    public record OrderItemDetail(String ticketTypeId, int quantity, double unitPrice) {}

    public record OrderReportRow(
            String bookingId,
            String bookingCode,
            String eventId,
            String eventTitle,
            String eventThumbnail,
            String organizer,
            String showtimeId,
            String customerName,
            String customerEmail,
            long tickets,
            double totalAmount,
            String paymentMethod,
            String status,
            Instant createdAt,
            Instant updatedAt,
            List<OrderItemDetail> items) {}

    public record OrdersReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            String completeness,
            List<String> warnings,
            OrdersSummary summary,
            OrdersSummary previous,
            List<OrdersTimelinePoint> timeline,
            List<OrderStatusDistribution> byStatus,
            List<PaymentMethodDistribution> byPaymentMethod,
            List<OrderReportRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}

    // 5. Sự kiện
    public record EventsSummary(
            long totalEvents,
            long onSaleEvents,
            long completedEvents,
            long eventsWithSales,
            long previousEventsWithSales) {}

    public record EventRankingItem(
            String eventId,
            String title,
            BigDecimal revenue,
            long tickets,
            long orders,
            Double salesRate) {}

    public record CategoryEventCount(String categoryId, String categoryName, long eventCount) {}

    public record EventComparisonRow(
            String eventId,
            String title,
            String thumbnailUrl,
            String organizer,
            String category,
            LocalDateTime startTime,
            LocalDateTime endTime,
            String locationName,
            String city,
            String status,
            long orders,
            long tickets,
            BigDecimal revenue,
            long openedTickets,
            long soldTicketsTotal,
            Double salesRate) {}

    public record EventsReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            String completeness,
            List<String> warnings,
            EventsSummary summary,
            List<EventRankingItem> ranking,
            List<CategoryEventCount> byCategory,
            List<EventComparisonRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}

    // 6. Check-in
    public record CheckinSummaryStats(
            long eligibleTickets,
            long checkedInTickets,
            long notCheckedInTickets,
            Double checkinRate,
            long failedScans,
            long excludedUpcomingEvents) {}

    public record CheckinPreviousStats(long checkedInTickets) {}

    public record CheckinTimelinePoint(String bucket, String label, long checkedIn, long failedScans) {}

    public record CheckinBreakdownItem(String id, String name, long eligibleTickets, long checkedInTickets, Double checkinRate) {}

    public record CheckinFailedReasonItem(String result, long count) {}

    public record CheckinEventRow(
            String eventId,
            String title,
            String thumbnailUrl,
            String organizer,
            String category,
            String status,
            LocalDateTime startTime,
            LocalDateTime endTime,
            long eligibleTickets,
            long checkedInTickets,
            long notCheckedInTickets,
            Double checkinRate,
            long failedScans,
            List<CheckinBreakdownItem> byShowtime,
            List<CheckinBreakdownItem> byTicketType,
            List<CheckinFailedReasonItem> failedReasons) {}

    public record CheckinReportResponse(
            LocalDate from,
            LocalDate to,
            String timezone,
            Instant generatedAt,
            Instant snapshotAt,
            String completeness,
            List<String> warnings,
            boolean hasFailedScanLogs,
            boolean hasGateData,
            boolean includeUpcoming,
            String timelineGranularity,
            CheckinSummaryStats summary,
            CheckinPreviousStats previous,
            List<CheckinTimelinePoint> timeline,
            List<CheckinEventRow> byEvent,
            List<CheckinEventRow> rows,
            int page,
            int size,
            long totalElements,
            int totalPages,
            CommonOptions options) {}
}
