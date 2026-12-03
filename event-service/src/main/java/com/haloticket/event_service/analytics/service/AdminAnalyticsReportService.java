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
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Dịch vụ tổng hợp dữ liệu thực tế cho 6 tab của module Báo cáo & thống kê quản trị.
 * Giữ nguyên múi giờ {@code Asia/Ho_Chi_Minh}, giới hạn 366 ngày, xuất tối đa 10.000 dòng,
 * không tạo số liệu giả hoặc tự suy đoán phí nền tảng.
 */
@Service
@RequiredArgsConstructor
public class AdminAnalyticsReportService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final int EXPORT_LIMIT = 10_000;
    private static final Set<Integer> ALLOWED_PAGE_SIZES = Set.of(5, 10, 20, 50);

    private final EventRepository events;
    private final PaymentReportClient payments;
    private final BookingInternalServiceClient bookings;
    private final TicketAdminReportClient ticketReports;

    // =========================================================================
    // 1. TỔNG QUAN
    // =========================================================================
    public OverviewReportResponse overview(
            String authorization, LocalDate from, LocalDate to,
            String q, String categoryId, String organizerId, String status, String location, String eventId,
            String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        if (hasText(eventId) && reportableEvents.stream().noneMatch(e -> eventId.equals(e.getId()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy sự kiện trong báo cáo");
        }
        ReportPaymentsResponse paymentResponse = fetchReportPayments(authorization, queryFrom, queryTo);
        List<String> bookingIds = paymentResponse.payments().stream()
                .map(ReportPayment::bookingId).filter(Objects::nonNull).distinct().toList();
        List<ReportBookingFact> facts = fetchReportFacts(authorization, bookingIds);

        Set<String> knownEventIds = allEvents.stream().map(Event::getId).collect(Collectors.toSet());
        List<Event> filtered = reportableEvents.stream()
                .filter(e -> matchesEvent(e, q, categoryId, organizerId, status, location, eventId))
                .toList();
        Map<String, Event> scopedEvents = filtered.stream().collect(Collectors.toMap(Event::getId, Function.identity()));

        List<String> warnings = new ArrayList<>();
        if (paymentResponse.missingTimestampCount() > 0) {
            warnings.add("Một số thanh toán thành công chưa có thời điểm xác nhận.");
        }
        Map<String, ReportBookingFact> factByBooking = deduplicateFacts(facts, warnings);
        Map<String, ReportPayment> paymentByBooking = deduplicateReportPayments(paymentResponse.payments(), warnings);
        if (factByBooking.keySet().stream().anyMatch(id -> !paymentByBooking.containsKey(id))) {
            warnings.add("Một số dữ liệu đơn hàng không khớp với thanh toán thành công.");
        }

        Map<String, SalesMetrics> current = new HashMap<>();
        Map<String, SalesMetrics> previous = new HashMap<>();
        Map<LocalDate, SalesMetrics> daily = new HashMap<>();
        boolean unmatched = false;

        for (ReportPayment payment : paymentByBooking.values()) {
            ReportBookingFact fact = factByBooking.get(payment.bookingId());
            if (fact == null || !isPaidBooking(fact.status())) {
                unmatched = true;
                continue;
            }
            Event event = scopedEvents.get(fact.eventId());
            if (event == null) {
                if (fact.eventId() == null || !knownEventIds.contains(fact.eventId())) unmatched = true;
                continue;
            }
            LocalDate date = payment.confirmedAt().atZone(ZONE).toLocalDate();
            Map<String, SalesMetrics> target = !date.isBefore(from) && !date.isAfter(to) ? current
                    : !date.isBefore(previousFrom) && date.isBefore(from) ? previous : null;
            if (target == null) continue;
            if (payment.revenue() == null || payment.revenue().signum() < 0 || fact.tickets() < 0) {
                warnings.add("Đã bỏ qua đơn hàng có doanh thu hoặc số vé không hợp lệ.");
                continue;
            }
            target.computeIfAbsent(event.getId(), k -> new SalesMetrics()).add(payment.revenue(), fact.tickets());
            if (target == current) {
                daily.computeIfAbsent(date, k -> new SalesMetrics()).add(payment.revenue(), fact.tickets());
            }
        }
        if (unmatched) {
            warnings.add("Một số thanh toán chưa khớp với sự kiện hoặc đơn đã thanh toán; các đơn này chưa được tính.");
        }

        Comparator<OverviewEventRow> comparator = overviewComparator(sort, dir);
        List<OverviewEventRow> allRows = filtered.stream().map(e -> {
            SalesMetrics m = current.get(e.getId());
            return new OverviewEventRow(
                    e.getId(), e.getTitle(), thumbnail(e), organizerNames(e), categoryName(e),
                    e.getLocationName(), e.getCity(), e.getStartTime(), e.getEndTime(),
                    statusName(e), m == null ? 0 : m.orders, m == null ? 0 : m.tickets, m == null ? ZERO : m.revenue);
        }).sorted(comparator).toList();

        checkExportLimit(export, allRows.size(), "sự kiện");

        List<TopEventMetric> topEvents = filtered.stream().map(e -> {
            SalesMetrics m = current.get(e.getId());
            return new TopEventMetric(e.getId(), e.getTitle(),
                    m == null ? ZERO : m.revenue, m == null ? 0 : m.orders, m == null ? 0 : m.tickets);
        }).sorted(Comparator.comparing(TopEventMetric::revenue).reversed()
                .thenComparing(TopEventMetric::tickets, Comparator.reverseOrder())
                .thenComparing(TopEventMetric::eventId))
                .limit(5)
                .toList();

        List<OverviewTimelinePoint> timeline = new ArrayList<>(span);
        for (int i = 0; i < span; i++) {
            LocalDate d = from.plusDays(i);
            SalesMetrics m = daily.getOrDefault(d, new SalesMetrics());
            timeline.add(new OverviewTimelinePoint(d, m.revenue, m.orders, m.tickets));
        }

        PageSlice<OverviewEventRow> paged = paginate(allRows, page, size, export);
        List<String> distinctWarnings = List.copyOf(new LinkedHashSet<>(warnings));

        return new OverviewReportResponse(
                from, to, ZONE.getId(), Instant.now(),
                distinctWarnings.isEmpty() ? "COMPLETE" : "PARTIAL",
                distinctWarnings,
                overviewSummary(filtered, current),
                overviewSummary(filtered, previous),
                List.copyOf(timeline),
                topEvents,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                buildOptions(reportableEvents, List.of(), List.of(), List.of(), List.of()));
    }

    // =========================================================================
    // 2. DOANH THU
    // =========================================================================
    public RevenueReportResponse revenue(
            String authorization, LocalDate from, LocalDate to,
            String q, String categoryId, String organizerId, String paymentMethod, String eventId,
            String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        List<Event> filtered = reportableEvents.stream()
                .filter(e -> matchesEvent(e, q, categoryId, organizerId, null, null, eventId))
                .toList();
        Map<String, Event> scopedEvents = filtered.stream().collect(Collectors.toMap(Event::getId, Function.identity()));
        Set<String> knownEventIds = allEvents.stream().map(Event::getId).collect(Collectors.toSet());

        FinancialReportResponse financial = fetchFinancialReport(authorization, queryFrom, queryTo);
        List<String> bookingIds = financial.payments().stream()
                .map(FinancialPaymentItem::bookingId).filter(Objects::nonNull).distinct().toList();
        List<ReportBookingFact> facts = fetchReportFacts(authorization, bookingIds);

        List<String> warnings = new ArrayList<>();
        if (financial.missingTimestampCount() > 0) {
            warnings.add("Một số thanh toán thành công chưa có thời điểm xác nhận.");
        }
        if (financial.undatedRefundCount() > 0) {
            warnings.add("Một số khoản hoàn tiền đã hoàn tất chưa có mốc thời gian.");
        }

        Map<String, ReportBookingFact> factByBooking = deduplicateFacts(facts, warnings);
        Map<String, FinancialPaymentItem> paymentByBooking = new LinkedHashMap<>();
        boolean dupPay = false;
        Set<String> methodsSeen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (FinancialPaymentItem item : financial.payments()) {
            if (item == null || item.bookingId() == null || item.confirmedAt() == null) continue;
            if (hasText(item.method())) methodsSeen.add(item.method().trim().toUpperCase(Locale.ROOT));
            if (paymentByBooking.putIfAbsent(item.bookingId(), item) != null) dupPay = true;
        }
        if (dupPay) warnings.add("Đã tính mỗi đơn hàng một lần do có thanh toán bị trùng.");

        Map<String, BigDecimal> currentGross = new HashMap<>();
        Map<String, BigDecimal> previousGross = new HashMap<>();
        Map<LocalDate, BigDecimal> dailyGross = new HashMap<>();
        Map<String, String> bookingEventMap = new HashMap<>();
        Set<String> matchedMethodBookings = new HashSet<>();

        boolean unmatched = false;
        for (FinancialPaymentItem payment : paymentByBooking.values()) {
            ReportBookingFact fact = factByBooking.get(payment.bookingId());
            if (fact == null || !isPaidBooking(fact.status())) {
                unmatched = true;
                continue;
            }
            if (hasText(paymentMethod)) {
                String m = payment.method() == null ? "" : payment.method().trim();
                if (!paymentMethod.equalsIgnoreCase(m)) continue;
            }
            Event event = scopedEvents.get(fact.eventId());
            if (event == null) {
                if (fact.eventId() == null || !knownEventIds.contains(fact.eventId())) unmatched = true;
                continue;
            }
            if (payment.revenue() == null || payment.revenue().signum() < 0) {
                warnings.add("Đã bỏ qua thanh toán có số tiền không hợp lệ.");
                continue;
            }
            bookingEventMap.put(payment.bookingId(), event.getId());
            matchedMethodBookings.add(payment.bookingId());

            LocalDate date = payment.confirmedAt().atZone(ZONE).toLocalDate();
            if (!date.isBefore(from) && !date.isAfter(to)) {
                currentGross.merge(event.getId(), payment.revenue(), BigDecimal::add);
                dailyGross.merge(date, payment.revenue(), BigDecimal::add);
            } else if (!date.isBefore(previousFrom) && date.isBefore(from)) {
                previousGross.merge(event.getId(), payment.revenue(), BigDecimal::add);
            }
        }
        if (unmatched) {
            warnings.add("Một số thanh toán chưa khớp với sự kiện hoặc đơn đã thanh toán; các đơn này chưa được tính.");
        }

        // Hoàn tiền: quy về sự kiện thông qua bookingEventMap / factByBooking để giữ nhất quán phạm vi
        Map<String, BigDecimal> currentRefund = new HashMap<>();
        Map<String, BigDecimal> previousRefund = new HashMap<>();
        Map<LocalDate, BigDecimal> dailyRefund = new HashMap<>();
        for (RefundFactItem refund : financial.refunds()) {
            if (refund == null || refund.refundedAt() == null || refund.amount() == null || refund.amount().signum() < 0) {
                continue;
            }
            String evId = bookingEventMap.get(refund.bookingId());
            if (evId == null) {
                if (hasText(paymentMethod) && !matchedMethodBookings.contains(refund.bookingId())) continue;
                ReportBookingFact f = factByBooking.get(refund.bookingId());
                if (f != null && scopedEvents.containsKey(f.eventId())) {
                    evId = f.eventId();
                }
            }
            if (evId == null) continue;
            LocalDate date = refund.refundedAt().atZone(ZONE).toLocalDate();
            if (!date.isBefore(from) && !date.isAfter(to)) {
                currentRefund.merge(evId, refund.amount(), BigDecimal::add);
                dailyRefund.merge(date, refund.amount(), BigDecimal::add);
            } else if (!date.isBefore(previousFrom) && date.isBefore(from)) {
                previousRefund.merge(evId, refund.amount(), BigDecimal::add);
            }
        }

        // Đối soát thực tế: CHỈ dùng bản ghi đã xác nhận trong payout_reconciliations
        Map<String, ReconciliationItem> reconByEvent = new HashMap<>();
        if (financial.reconciliations() != null) {
            for (ReconciliationItem rec : financial.reconciliations()) {
                if (rec.eventId() != null) reconByEvent.putIfAbsent(rec.eventId(), rec);
            }
        }

        BigDecimal totalPlatformFees = ZERO;
        int reconciledCount = 0;
        List<RevenueEventRow> allRows = new ArrayList<>(filtered.size());
        Map<String, CategoryAccumulator> categoryMap = new LinkedHashMap<>();

        for (Event e : filtered) {
            BigDecimal gross = currentGross.getOrDefault(e.getId(), ZERO);
            BigDecimal refund = currentRefund.getOrDefault(e.getId(), ZERO);
            BigDecimal net = gross.subtract(refund);
            ReconciliationItem rec = reconByEvent.get(e.getId());
            Long fee = null;
            Long payable = null;
            String reconStatus = "UNRECONCILED";
            if (rec != null) {
                reconciledCount++;
                fee = rec.platformFees() == null ? 0L : rec.platformFees();
                long g = rec.grossCollected() == null ? 0L : rec.grossCollected();
                long r = rec.refunds() == null ? 0L : rec.refunds();
                payable = Math.max(0L, g - fee - r);
                reconStatus = "RECONCILED";
                totalPlatformFees = totalPlatformFees.add(BigDecimal.valueOf(fee));
            }
            allRows.add(new RevenueEventRow(
                    e.getId(), e.getTitle(), thumbnail(e), categoryName(e), organizerNames(e), statusName(e),
                    gross, refund, net, fee, payable, reconStatus));

            String catId = e.getCategory() != null ? e.getCategory().getId() : "UNCATEGORIZED";
            String catName = categoryName(e).isEmpty() ? "Khác" : categoryName(e);
            categoryMap.computeIfAbsent(catId, k -> new CategoryAccumulator(catId, catName)).add(gross, net);
        }

        allRows.sort(revenueComparator(sort, dir));
        checkExportLimit(export, allRows.size(), "sự kiện");

        BigDecimal sumGross = currentGross.values().stream().reduce(ZERO, BigDecimal::add);
        BigDecimal sumRefund = currentRefund.values().stream().reduce(ZERO, BigDecimal::add);
        BigDecimal sumNet = sumGross.subtract(sumRefund);
        BigDecimal prevGross = previousGross.values().stream().reduce(ZERO, BigDecimal::add);
        BigDecimal prevRefund = previousRefund.values().stream().reduce(ZERO, BigDecimal::add);
        BigDecimal prevNet = prevGross.subtract(prevRefund);

        List<CategoryRevenueShare> byCategory = categoryMap.values().stream()
                .filter(c -> c.gross.signum() > 0 || categoryMap.size() <= 8)
                .map(c -> {
                    double share = sumGross.signum() > 0
                            ? c.gross.doubleValue() * 100.0 / sumGross.doubleValue()
                            : 0.0;
                    return new CategoryRevenueShare(c.id, c.name, c.gross, c.net, round2(share));
                })
                .sorted(Comparator.comparing(CategoryRevenueShare::grossRevenue).reversed()
                        .thenComparing(CategoryRevenueShare::categoryName))
                .toList();

        List<RevenueTimelinePoint> timeline = new ArrayList<>(span);
        for (int i = 0; i < span; i++) {
            LocalDate d = from.plusDays(i);
            BigDecimal g = dailyGross.getOrDefault(d, ZERO);
            BigDecimal r = dailyRefund.getOrDefault(d, ZERO);
            timeline.add(new RevenueTimelinePoint(d, g, r, g.subtract(r)));
        }

        PageSlice<RevenueEventRow> paged = paginate(allRows, page, size, export);
        List<String> distinctWarnings = List.copyOf(new LinkedHashSet<>(warnings));

        return new RevenueReportResponse(
                from, to, ZONE.getId(), Instant.now(),
                distinctWarnings.isEmpty() ? "COMPLETE" : "PARTIAL",
                distinctWarnings,
                new RevenueSummary(sumGross, sumRefund, sumNet, totalPlatformFees, reconciledCount, filtered.size()),
                new RevenueSummary(prevGross, prevRefund, prevNet, null, 0, filtered.size()),
                List.copyOf(timeline),
                byCategory,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                buildOptions(reportableEvents, List.copyOf(methodsSeen), List.of(), List.of(), List.of()));
    }

    // =========================================================================
    // 3. BÁN VÉ
    // =========================================================================
    public TicketsReportResponse tickets(
            String authorization, LocalDate from, LocalDate to,
            String q, String categoryId, String organizerId, String status, String eventId, String ticketTypeId,
            String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        List<Event> eventMatches = reportableEvents.stream()
                .filter(e -> matchesEvent(e, null, categoryId, organizerId, status, null, eventId))
                .toList();
        Map<String, Event> scopedEvents = eventMatches.stream().collect(Collectors.toMap(Event::getId, Function.identity()));

        InventoryReportResponse inventory = fetchTicketInventory();
        List<PaidItemReportRow> paidItems = fetchPaidItems(authorization, queryFrom, queryTo);

        String query = hasText(q) ? q.trim().toLowerCase(Locale.ROOT) : null;

        // Thống kê số vé bán theo từng ticketTypeId trong kỳ hiện tại & kỳ trước + theo ngày
        Map<String, Long> periodSoldByType = new HashMap<>();
        Map<String, Long> previousPeriodSoldByType = new HashMap<>();
        Map<LocalDate, Map<String, Long>> dailySoldByType = new HashMap<>();

        // Lọc các hạng vé thuộc phạm vi sự kiện + filter q + ticketTypeId
        List<TicketTypeInventoryRow> allScopedEventTypes = inventory.items().stream()
                .filter(t -> scopedEvents.containsKey(t.eventId()))
                .toList();

        List<TicketTypeInventoryRow> filteredTypes = allScopedEventTypes.stream()
                .filter(t -> {
                    if (hasText(ticketTypeId) && !ticketTypeId.equals(t.ticketTypeId())) return false;
                    if (query != null) {
                        Event e = scopedEvents.get(t.eventId());
                        boolean hit = contains(t.name(), query) || contains(t.ticketTypeId(), query)
                                || (e != null && (contains(e.getTitle(), query) || contains(e.getId(), query)
                                || organizers(e).stream().anyMatch(o -> contains(o.getName(), query))));
                        if (!hit) return false;
                    }
                    return true;
                })
                .toList();

        Set<String> allowedTypeIds = filteredTypes.stream()
                .map(TicketTypeInventoryRow::ticketTypeId).collect(Collectors.toSet());

        for (PaidItemReportRow item : paidItems) {
            if (item.paidAt() == null || !allowedTypeIds.contains(item.ticketTypeId())) continue;
            LocalDate date = item.paidAt().atZone(ZONE).toLocalDate();
            long qty = Math.max(0, item.quantity());
            if (!date.isBefore(from) && !date.isAfter(to)) {
                periodSoldByType.merge(item.ticketTypeId(), qty, Long::sum);
                dailySoldByType.computeIfAbsent(date, k -> new HashMap<>())
                        .merge(item.ticketTypeId(), qty, Long::sum);
            } else if (!date.isBefore(previousFrom) && date.isBefore(from)) {
                previousPeriodSoldByType.merge(item.ticketTypeId(), qty, Long::sum);
            }
        }

        long openedTotal = 0;
        long soldSnapshotTotal = 0;
        long heldTotal = 0;
        long availableTotal = 0;
        long revokedTotal = 0;
        long periodSoldTotal = periodSoldByType.values().stream().mapToLong(Long::longValue).sum();
        long previousPeriodSoldTotal = previousPeriodSoldByType.values().stream().mapToLong(Long::longValue).sum();

        Map<String, long[]> eventPerfMap = new LinkedHashMap<>();
        List<TicketSalesRow> allRows = new ArrayList<>(filteredTypes.size());
        List<TicketTypeLegendItem> legend = new ArrayList<>();

        for (TicketTypeInventoryRow t : filteredTypes) {
            Event e = scopedEvents.get(t.eventId());
            if (e == null) continue;
            long opened = t.openedQuantity();
            long issued = t.issuedQuantity();
            long periodQty = periodSoldByType.getOrDefault(t.ticketTypeId(), 0L);
            int held = t.heldQuantity();
            int avail = t.availableQuantity();
            long revoked = t.revokedQuantity();

            openedTotal += opened;
            soldSnapshotTotal += issued;
            heldTotal += held;
            availableTotal += avail;
            revokedTotal += revoked;

            long[] perf = eventPerfMap.computeIfAbsent(e.getId(), k -> new long[3]);
            perf[0] += opened;
            perf[1] += issued;
            perf[2] += avail;

            Double rate = opened > 0 ? round2(Math.min(100.0, issued * 100.0 / opened)) : null;
            allRows.add(new TicketSalesRow(
                    t.ticketTypeId(), e.getId(), t.showtimeId(), e.getTitle(), thumbnail(e),
                    categoryName(e), organizerNames(e), t.name(), t.price(),
                    opened, issued, periodQty, held, avail, revoked, rate,
                    t.initialQuantityKnown(), t.hasStockDiscrepancy()));
            legend.add(new TicketTypeLegendItem(t.ticketTypeId(), t.name(), e.getId(), e.getTitle()));
        }

        allRows.sort(ticketsComparator(sort, dir));
        checkExportLimit(export, allRows.size(), "hạng vé");

        List<EventTicketPerformance> byEvent = new ArrayList<>();
        eventPerfMap.forEach((evId, counts) -> {
            Event e = scopedEvents.get(evId);
            if (e != null) {
                Double rate = counts[0] > 0 ? round2(Math.min(100.0, counts[1] * 100.0 / counts[0])) : null;
                byEvent.add(new EventTicketPerformance(evId, e.getTitle(), counts[0], counts[1], counts[2], rate));
            }
        });
        byEvent.sort(Comparator.comparing(EventTicketPerformance::soldTickets).reversed()
                .thenComparing(EventTicketPerformance::eventId));

        List<TicketTimelinePoint> timeline = new ArrayList<>(span);
        for (int i = 0; i < span; i++) {
            LocalDate d = from.plusDays(i);
            Map<String, Long> byType = dailySoldByType.getOrDefault(d, Map.of());
            long totalDay = byType.values().stream().mapToLong(Long::longValue).sum();
            timeline.add(new TicketTimelinePoint(d, totalDay, Map.copyOf(byType)));
        }

        Double overallRate = openedTotal > 0 ? round2(Math.min(100.0, soldSnapshotTotal * 100.0 / openedTotal)) : null;
        PageSlice<TicketSalesRow> paged = paginate(allRows, page, size, export);

        // Danh sách hạng vé phụ thuộc vào eventId nếu đã chọn sự kiện
        List<DependentOption> typeOptions = inventory.items().stream()
                .filter(t -> !hasText(eventId) || eventId.equals(t.eventId()))
                .filter(t -> scopedEvents.containsKey(t.eventId()))
                .map(t -> new DependentOption(t.ticketTypeId(), t.name(), t.eventId()))
                .sorted(Comparator.comparing(DependentOption::name, String.CASE_INSENSITIVE_ORDER))
                .toList();

        return new TicketsReportResponse(
                from, to, ZONE.getId(), Instant.now(), inventory.snapshotAt(),
                "COMPLETE", List.of(),
                new TicketsSummary(openedTotal, soldSnapshotTotal, periodSoldTotal, previousPeriodSoldTotal,
                        heldTotal, availableTotal, soldSnapshotTotal, revokedTotal, overallRate),
                List.copyOf(timeline),
                legend,
                byEvent,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                buildOptions(reportableEvents, List.of(), typeOptions, List.of(), List.of()));
    }

    // =========================================================================
    // 4. ĐƠN HÀNG
    // =========================================================================
    public OrdersReportResponse orders(
            String authorization, LocalDate from, LocalDate to,
            String q, String organizerId, String eventId, String paymentMethod, String status,
            Double minAmount, Double maxAmount, String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        Map<String, Event> reportableMap = reportableEvents.stream()
                .collect(Collectors.toMap(Event::getId, Function.identity()));

        List<AdminOrderReportRow> rawOrders = fetchAdminOrderReport(authorization, queryFrom, queryTo);
        Set<String> methodsSeen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> statusesSeen = new TreeSet<>();

        String query = hasText(q) ? q.trim().toLowerCase(Locale.ROOT) : null;
        List<AdminOrderReportRow> baseMatching = new ArrayList<>();
        for (AdminOrderReportRow o : rawOrders) {
            Event e = reportableMap.get(o.eventId());
            if (e == null) continue;
            if (hasText(paymentMethod) || hasText(o.paymentMethod())) {
                if (hasText(o.paymentMethod())) methodsSeen.add(o.paymentMethod().trim().toUpperCase(Locale.ROOT));
            }
            if (hasText(o.status())) statusesSeen.add(o.status());

            if (hasText(organizerId) && organizers(e).stream().noneMatch(org -> organizerId.equals(org.getId()))) continue;
            if (hasText(eventId) && !eventId.equals(o.eventId())) continue;
            if (hasText(paymentMethod)) {
                String pm = o.paymentMethod() == null ? "" : o.paymentMethod().trim();
                if (!paymentMethod.equalsIgnoreCase(pm)) continue;
            }
            if (minAmount != null && o.totalAmount() < minAmount) continue;
            if (maxAmount != null && o.totalAmount() > maxAmount) continue;
            if (query != null) {
                boolean hit = contains(o.bookingCode(), query) || contains(o.bookingId(), query)
                        || contains(o.customerName(), query) || contains(o.customerEmail(), query)
                        || contains(e.getTitle(), query);
                if (!hit) continue;
            }
            baseMatching.add(o);
        }

        // Trạng thái đơn cho phép chọn chip trạng thái sau các bộ lọc nền
        List<AdminOrderReportRow> currentAllStatuses = new ArrayList<>();
        List<AdminOrderReportRow> previousFiltered = new ArrayList<>();
        List<AdminOrderReportRow> currentFiltered = new ArrayList<>();

        for (AdminOrderReportRow o : baseMatching) {
            if (o.createdAt() == null) continue;
            LocalDate d = o.createdAt().atZone(ZONE).toLocalDate();
            boolean inCurrent = !d.isBefore(from) && !d.isAfter(to);
            boolean inPrevious = !d.isBefore(previousFrom) && d.isBefore(from);
            if (inCurrent) currentAllStatuses.add(o);

            if (hasText(status) && !"ALL".equalsIgnoreCase(status)) {
                if ("CANCELLED_GROUP".equalsIgnoreCase(status)) {
                    if (!isCancelledOrRefundedStatus(o.status())) continue;
                } else if ("PAID_GROUP".equalsIgnoreCase(status)) {
                    if (!isPaidOrderStatus(o.status())) continue;
                } else if (!status.equalsIgnoreCase(o.status())) {
                    continue;
                }
            }
            if (inCurrent) currentFiltered.add(o);
            else if (inPrevious) previousFiltered.add(o);
        }

        OrdersSummary curSummary = summarizeOrders(currentFiltered);
        OrdersSummary prevSummary = summarizeOrders(previousFiltered);

        Map<LocalDate, long[]> dailyBuckets = new HashMap<>();
        Map<String, long[]> methodBuckets = new LinkedHashMap<>();
        Map<String, Double> methodAmounts = new LinkedHashMap<>();

        for (AdminOrderReportRow o : currentFiltered) {
            LocalDate d = o.createdAt().atZone(ZONE).toLocalDate();
            long[] bucket = dailyBuckets.computeIfAbsent(d, k -> new long[5]);
            switch (normalizeOrderGroup(o.status())) {
                case "PAID" -> bucket[0]++;
                case "PENDING" -> bucket[1]++;
                case "CANCELLED" -> bucket[2]++;
                case "EXPIRED" -> bucket[3]++;
                case "REFUNDED" -> bucket[4]++;
            }
            String methodKey = hasText(o.paymentMethod()) ? o.paymentMethod().trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
            methodBuckets.computeIfAbsent(methodKey, k -> new long[1])[0]++;
            methodAmounts.merge(methodKey, o.totalAmount(), Double::sum);
        }

        List<OrdersTimelinePoint> timeline = new ArrayList<>(span);
        for (int i = 0; i < span; i++) {
            LocalDate d = from.plusDays(i);
            long[] b = dailyBuckets.getOrDefault(d, new long[5]);
            timeline.add(new OrdersTimelinePoint(d, b[0], b[1], b[2], b[3], b[4]));
        }

        List<OrderStatusDistribution> byStatus = List.of(
                new OrderStatusDistribution("PAID", curSummary.paidOrders(),
                        curSummary.totalOrders() > 0 ? round2(curSummary.paidOrders() * 100.0 / curSummary.totalOrders()) : 0.0),
                new OrderStatusDistribution("PENDING", curSummary.pendingOrders(),
                        curSummary.totalOrders() > 0 ? round2(curSummary.pendingOrders() * 100.0 / curSummary.totalOrders()) : 0.0),
                new OrderStatusDistribution("CANCELLED", curSummary.cancelledOrders(),
                        curSummary.totalOrders() > 0 ? round2(curSummary.cancelledOrders() * 100.0 / curSummary.totalOrders()) : 0.0),
                new OrderStatusDistribution("EXPIRED", curSummary.expiredOrders(),
                        curSummary.totalOrders() > 0 ? round2(curSummary.expiredOrders() * 100.0 / curSummary.totalOrders()) : 0.0),
                new OrderStatusDistribution("REFUNDED", curSummary.refundedOrders(),
                        curSummary.totalOrders() > 0 ? round2(curSummary.refundedOrders() * 100.0 / curSummary.totalOrders()) : 0.0))
                .stream().filter(s -> s.count() > 0).toList();

        List<PaymentMethodDistribution> byPaymentMethod = methodBuckets.entrySet().stream()
                .map(entry -> new PaymentMethodDistribution(
                        entry.getKey(),
                        entry.getValue()[0],
                        methodAmounts.getOrDefault(entry.getKey(), 0.0),
                        curSummary.totalOrders() > 0 ? round2(entry.getValue()[0] * 100.0 / curSummary.totalOrders()) : 0.0))
                .sorted(Comparator.comparingLong(PaymentMethodDistribution::count).reversed())
                .toList();

        List<OrderReportRow> allRows = currentFiltered.stream().map(o -> {
            Event e = reportableMap.get(o.eventId());
            return new OrderReportRow(
                    o.bookingId(), o.bookingCode(), o.eventId(),
                    e != null ? e.getTitle() : o.eventId(),
                    e != null ? thumbnail(e) : null,
                    e != null ? organizerNames(e) : "",
                    o.showtimeId(), o.customerName(), o.customerEmail(),
                    o.tickets(), o.totalAmount(), o.paymentMethod(), o.status(),
                    o.createdAt(), o.updatedAt(),
                    o.items() == null ? List.of() : o.items().stream()
                            .map(it -> new OrderItemDetail(it.ticketTypeId(), it.quantity(), it.unitPrice()))
                            .toList());
        }).sorted(ordersComparator(sort, dir)).toList();

        checkExportLimit(export, allRows.size(), "đơn hàng");
        PageSlice<OrderReportRow> paged = paginate(allRows, page, size, export);

        CommonOptions opts = buildOptions(reportableEvents, List.copyOf(methodsSeen), List.of(), List.of(), List.of());
        CommonOptions orderOpts = new CommonOptions(
                opts.categories(), opts.organizers(), List.copyOf(statusesSeen), opts.events(),
                opts.locations(), opts.paymentMethods(), opts.ticketTypes(), opts.showtimes(), opts.gates());

        return new OrdersReportResponse(
                from, to, ZONE.getId(), Instant.now(),
                "COMPLETE", List.of(),
                curSummary, prevSummary,
                List.copyOf(timeline),
                byStatus,
                byPaymentMethod,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                orderOpts);
    }

    // =========================================================================
    // 5. SỰ KIỆN
    // =========================================================================
    public EventsReportResponse events(
            String authorization, LocalDate from, LocalDate to,
            String q, String categoryId, String organizerId, String status, String location,
            String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        List<Event> filtered = reportableEvents.stream()
                .filter(e -> matchesEvent(e, q, categoryId, organizerId, status, location, null))
                .toList();
        Map<String, Event> scopedEvents = filtered.stream().collect(Collectors.toMap(Event::getId, Function.identity()));
        Set<String> knownEventIds = allEvents.stream().map(Event::getId).collect(Collectors.toSet());

        ReportPaymentsResponse paymentResponse = fetchReportPayments(authorization, queryFrom, queryTo);
        List<String> bookingIds = paymentResponse.payments().stream()
                .map(ReportPayment::bookingId).filter(Objects::nonNull).distinct().toList();
        List<ReportBookingFact> facts = fetchReportFacts(authorization, bookingIds);
        InventoryReportResponse inventory = fetchTicketInventory();

        List<String> warnings = new ArrayList<>();
        if (paymentResponse.missingTimestampCount() > 0) warnings.add("Một số thanh toán thành công chưa có thời điểm xác nhận.");
        Map<String, ReportBookingFact> factByBooking = deduplicateFacts(facts, warnings);
        Map<String, ReportPayment> paymentByBooking = deduplicateReportPayments(paymentResponse.payments(), warnings);

        Map<String, SalesMetrics> current = new HashMap<>();
        Map<String, SalesMetrics> previous = new HashMap<>();
        boolean unmatched = false;
        for (ReportPayment payment : paymentByBooking.values()) {
            ReportBookingFact fact = factByBooking.get(payment.bookingId());
            if (fact == null || !isPaidBooking(fact.status())) { unmatched = true; continue; }
            Event event = scopedEvents.get(fact.eventId());
            if (event == null) {
                if (fact.eventId() == null || !knownEventIds.contains(fact.eventId())) unmatched = true;
                continue;
            }
            LocalDate date = payment.confirmedAt().atZone(ZONE).toLocalDate();
            Map<String, SalesMetrics> target = !date.isBefore(from) && !date.isAfter(to) ? current
                    : !date.isBefore(previousFrom) && date.isBefore(from) ? previous : null;
            if (target == null) continue;
            if (payment.revenue() == null || payment.revenue().signum() < 0 || fact.tickets() < 0) continue;
            target.computeIfAbsent(event.getId(), k -> new SalesMetrics()).add(payment.revenue(), fact.tickets());
        }
        if (unmatched) warnings.add("Một số thanh toán chưa khớp với sự kiện hoặc đơn đã thanh toán; các đơn này chưa được tính.");

        Map<String, long[]> inventoryByEvent = new HashMap<>();
        for (TicketTypeInventoryRow item : inventory.items()) {
            if (!scopedEvents.containsKey(item.eventId())) continue;
            long[] counts = inventoryByEvent.computeIfAbsent(item.eventId(), k -> new long[2]);
            counts[0] += item.openedQuantity();
            counts[1] += item.issuedQuantity();
        }

        long onSale = 0, completed = 0, withSales = 0, prevWithSales = 0;
        Map<String, CategoryCountAcc> catCounts = new LinkedHashMap<>();
        List<EventComparisonRow> allRows = new ArrayList<>(filtered.size());

        for (Event e : filtered) {
            if (e.getEventStatus() == EventStatus.APPROVED || e.getEventStatus() == EventStatus.LIVE) onSale++;
            if (e.getEventStatus() == EventStatus.COMPLETED) completed++;
            SalesMetrics m = current.get(e.getId());
            if (m != null && m.orders > 0) withSales++;
            SalesMetrics pm = previous.get(e.getId());
            if (pm != null && pm.orders > 0) prevWithSales++;

            long[] inv = inventoryByEvent.getOrDefault(e.getId(), new long[]{0L, 0L});
            Double rate = inv[0] > 0 ? round2(Math.min(100.0, inv[1] * 100.0 / inv[0])) : null;

            allRows.add(new EventComparisonRow(
                    e.getId(), e.getTitle(), thumbnail(e), organizerNames(e), categoryName(e),
                    e.getStartTime(), e.getEndTime(), e.getLocationName(), e.getCity(), statusName(e),
                    m == null ? 0 : m.orders, m == null ? 0 : m.tickets, m == null ? ZERO : m.revenue,
                    inv[0], inv[1], rate));

            String catId = e.getCategory() != null ? e.getCategory().getId() : "UNCATEGORIZED";
            String catName = categoryName(e).isEmpty() ? "Khác" : categoryName(e);
            catCounts.computeIfAbsent(catId, k -> new CategoryCountAcc(catId, catName)).count++;
        }

        List<EventRankingItem> ranking = allRows.stream()
                .map(r -> new EventRankingItem(r.eventId(), r.title(), r.revenue(), r.tickets(), r.orders(), r.salesRate()))
                .toList();

        allRows.sort(eventsComparator(sort, dir));
        checkExportLimit(export, allRows.size(), "sự kiện");

        List<CategoryEventCount> byCategory = catCounts.values().stream()
                .map(c -> new CategoryEventCount(c.id, c.name, c.count))
                .sorted(Comparator.comparingLong(CategoryEventCount::eventCount).reversed()
                        .thenComparing(CategoryEventCount::categoryName))
                .toList();

        PageSlice<EventComparisonRow> paged = paginate(allRows, page, size, export);
        List<String> distinctWarnings = List.copyOf(new LinkedHashSet<>(warnings));

        return new EventsReportResponse(
                from, to, ZONE.getId(), Instant.now(),
                distinctWarnings.isEmpty() ? "COMPLETE" : "PARTIAL",
                distinctWarnings,
                new EventsSummary(filtered.size(), onSale, completed, withSales, prevWithSales),
                ranking,
                byCategory,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                buildOptions(reportableEvents, List.of(), List.of(), List.of(), List.of()));
    }

    // =========================================================================
    // 6. CHECK-IN
    // =========================================================================
    public CheckinReportResponse checkin(
            String authorization, LocalDate from, LocalDate to,
            String q, String organizerId, String eventId, String showtimeId, String gate,
            boolean includeUpcoming, String sort, String dir, int page, int size, boolean export) {
        validatePeriodAndPage(from, to, page, size);
        int span = Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDate previousFrom = from.minusDays(span);
        Instant queryFrom = previousFrom.atStartOfDay(ZONE).toInstant();
        Instant queryTo = to.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Event> allEvents = loadAllEvents();
        List<Event> reportableEvents = reportableEvents(allEvents);
        Map<String, List<EventShowtime>> showtimesByEvent = loadShowtimesMap(reportableEvents);
        LocalDateTime now = LocalDateTime.now(ZONE);

        List<Event> filterMatched = reportableEvents.stream()
                .filter(e -> matchesEvent(e, q, null, organizerId, null, null, eventId))
                .toList();

        long excludedUpcoming = 0;
        List<Event> scopedEvents = new ArrayList<>();
        boolean forceIncludeSelectedEvent = hasText(eventId) || includeUpcoming;
        for (Event e : filterMatched) {
            boolean started = hasEventStarted(e, showtimesByEvent.getOrDefault(e.getId(), List.of()), showtimeId, now);
            if (!started && !forceIncludeSelectedEvent) {
                excludedUpcoming++;
                continue;
            }
            scopedEvents.add(e);
        }
        Map<String, Event> scopedMap = scopedEvents.stream().collect(Collectors.toMap(Event::getId, Function.identity()));

        CheckinReportDataResponse data = fetchCheckinData(queryFrom, queryTo);

        // Chuẩn bị tùy chọn cổng & suất diễn
        Set<String> gateSet = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (CheckinTimestampRow row : data.checkinsInRange()) {
            if (hasText(row.gate()) && !"UNKNOWN_STAFF".equals(row.gate())) gateSet.add(row.gate());
        }
        boolean hasGateData = gateSet.size() > 1;

        List<DependentOption> showtimeOptions = new ArrayList<>();
        for (Event e : filterMatched) {
            if (hasText(eventId) && !eventId.equals(e.getId())) continue;
            for (EventShowtime st : showtimesByEvent.getOrDefault(e.getId(), List.of())) {
                showtimeOptions.add(new DependentOption(st.getId(), st.getName(), e.getId()));
            }
        }

        // Gom số vé hợp lệ và số vé đã check-in duy nhất theo sự kiện, suất diễn, hạng vé
        Map<String, Long> eligibleByEvent = new HashMap<>();
        Map<String, Long> checkedInByEvent = new HashMap<>();
        Map<String, Map<String, long[]>> eventShowtimeAcc = new HashMap<>();
        Map<String, Map<String, long[]>> eventTypeAcc = new HashMap<>();
        Map<String, String> typeNameMap = new HashMap<>();
        Map<String, Map<String, String>> showtimeNameByEvent = new HashMap<>();

        for (Event e : scopedEvents) {
            Map<String, String> stNames = new HashMap<>();
            for (EventShowtime st : showtimesByEvent.getOrDefault(e.getId(), List.of())) {
                stNames.put(st.getId(), st.getName());
            }
            showtimeNameByEvent.put(e.getId(), stNames);
        }

        for (TicketEligibilityRow row : data.eligibility()) {
            if (!scopedMap.containsKey(row.eventId())) continue;
            if (hasText(showtimeId) && !showtimeId.equals(row.showtimeId())) continue;
            long count = row.count();
            eligibleByEvent.merge(row.eventId(), count, Long::sum);
            String stKey = hasText(row.showtimeId()) ? row.showtimeId() : "DEFAULT";
            eventShowtimeAcc.computeIfAbsent(row.eventId(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(stKey, k -> new long[2])[0] += count;
            if (hasText(row.ticketTypeId())) {
                typeNameMap.put(row.ticketTypeId(), row.ticketTypeName());
                eventTypeAcc.computeIfAbsent(row.eventId(), k -> new LinkedHashMap<>())
                        .computeIfAbsent(row.ticketTypeId(), k -> new long[2])[0] += count;
            }
        }

        for (ValidCheckinCountRow row : data.validCheckinCounts()) {
            if (!scopedMap.containsKey(row.eventId())) continue;
            if (hasText(showtimeId) && !showtimeId.equals(row.showtimeId())) continue;
            long count = row.count();
            checkedInByEvent.merge(row.eventId(), count, Long::sum);
            String stKey = hasText(row.showtimeId()) ? row.showtimeId() : "DEFAULT";
            eventShowtimeAcc.computeIfAbsent(row.eventId(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(stKey, k -> new long[2])[1] += count;
            if (hasText(row.ticketTypeId())) {
                eventTypeAcc.computeIfAbsent(row.eventId(), k -> new LinkedHashMap<>())
                        .computeIfAbsent(row.ticketTypeId(), k -> new long[2])[1] += count;
            }
        }

        Map<String, Long> failedByEvent = new HashMap<>();
        Map<String, Map<String, Long>> failedReasonByEvent = new HashMap<>();
        if (data.hasFailedScanLogs()) {
            for (FailedAttemptSummaryRow row : data.failedAttempts()) {
                if (row.eventId() == null || !scopedMap.containsKey(row.eventId())) continue;
                if (hasText(showtimeId) && !showtimeId.equals(row.showtimeId())) continue;
                failedByEvent.merge(row.eventId(), row.count(), Long::sum);
                if (hasText(row.result())) {
                    failedReasonByEvent.computeIfAbsent(row.eventId(), k -> new LinkedHashMap<>())
                            .merge(row.result(), row.count(), Long::sum);
                }
            }
        }

        // Chuỗi thời gian check-in: theo giờ nếu chọn 1 sự kiện hoặc 1 suất diễn, ngược lại theo ngày
        boolean hourlyMode = hasText(eventId) || hasText(showtimeId);
        Map<Integer, long[]> hourBuckets = new TreeMap<>();
        Map<LocalDate, long[]> dayBuckets = new HashMap<>();
        long previousCheckedInPeriod = 0;

        for (CheckinTimestampRow ev : data.checkinsInRange()) {
            if (!scopedMap.containsKey(ev.eventId()) || ev.checkedInAt() == null) continue;
            if (hasText(showtimeId) && !showtimeId.equals(ev.showtimeId())) continue;
            if (hasText(gate) && !gate.equals(ev.gate())) continue;
            ZonedDateTime zdt = ev.checkedInAt().atZone(ZONE);
            LocalDate d = zdt.toLocalDate();
            if (!d.isBefore(from) && !d.isAfter(to)) {
                if (hourlyMode) {
                    hourBuckets.computeIfAbsent(zdt.getHour(), k -> new long[2])[0]++;
                } else {
                    dayBuckets.computeIfAbsent(d, k -> new long[2])[0]++;
                }
            } else if (!d.isBefore(previousFrom) && d.isBefore(from)) {
                previousCheckedInPeriod++;
            }
        }
        if (data.hasFailedScanLogs()) {
            for (FailedAttemptEventRow fv : data.failedEvents()) {
                if (fv.eventId() == null || !scopedMap.containsKey(fv.eventId()) || fv.attemptedAt() == null) continue;
                if (hasText(showtimeId) && !showtimeId.equals(fv.showtimeId())) continue;
                ZonedDateTime zdt = fv.attemptedAt().atZone(ZONE);
                LocalDate d = zdt.toLocalDate();
                if (!d.isBefore(from) && !d.isAfter(to)) {
                    if (hourlyMode) hourBuckets.computeIfAbsent(zdt.getHour(), k -> new long[2])[1]++;
                    else dayBuckets.computeIfAbsent(d, k -> new long[2])[1]++;
                }
            }
        }

        List<CheckinTimelinePoint> timeline = new ArrayList<>();
        if (hourlyMode) {
            int minHour = hourBuckets.isEmpty() ? 8 : Math.min(8, hourBuckets.keySet().stream().min(Integer::compareTo).orElse(8));
            int maxHour = hourBuckets.isEmpty() ? 22 : Math.max(21, hourBuckets.keySet().stream().max(Integer::compareTo).orElse(22));
            for (int h = minHour; h <= maxHour; h++) {
                long[] counts = hourBuckets.getOrDefault(h, new long[2]);
                String label = String.format("%02d:00", h);
                timeline.add(new CheckinTimelinePoint(label, label, counts[0], counts[1]));
            }
        } else {
            for (int i = 0; i < span; i++) {
                LocalDate d = from.plusDays(i);
                long[] counts = dayBuckets.getOrDefault(d, new long[2]);
                timeline.add(new CheckinTimelinePoint(d.toString(), d.toString(), counts[0], counts[1]));
            }
        }

        long totalEligible = 0;
        long totalCheckedIn = 0;
        long totalFailed = 0;
        List<CheckinEventRow> allRows = new ArrayList<>(scopedEvents.size());

        for (Event e : scopedEvents) {
            long eligible = eligibleByEvent.getOrDefault(e.getId(), 0L);
            long checked = Math.min(eligible, checkedInByEvent.getOrDefault(e.getId(), 0L));
            long remaining = Math.max(0L, eligible - checked);
            long failed = failedByEvent.getOrDefault(e.getId(), 0L);
            totalEligible += eligible;
            totalCheckedIn += checked;
            totalFailed += failed;

            Double rate = eligible > 0 ? round2(Math.min(100.0, checked * 100.0 / eligible)) : null;

            Map<String, String> stNames = showtimeNameByEvent.getOrDefault(e.getId(), Map.of());
            List<CheckinBreakdownItem> byShowtime = eventShowtimeAcc.getOrDefault(e.getId(), Map.of()).entrySet().stream()
                    .map(entry -> {
                        long stElig = entry.getValue()[0];
                        long stIn = Math.min(stElig, entry.getValue()[1]);
                        Double stRate = stElig > 0 ? round2(Math.min(100.0, stIn * 100.0 / stElig)) : null;
                        String stLabel = "DEFAULT".equals(entry.getKey()) ? "Toàn sự kiện" : stNames.getOrDefault(entry.getKey(), entry.getKey());
                        return new CheckinBreakdownItem(entry.getKey(), stLabel, stElig, stIn, stRate);
                    }).toList();

            List<CheckinBreakdownItem> byType = eventTypeAcc.getOrDefault(e.getId(), Map.of()).entrySet().stream()
                    .map(entry -> {
                        long tElig = entry.getValue()[0];
                        long tIn = Math.min(tElig, entry.getValue()[1]);
                        Double tRate = tElig > 0 ? round2(Math.min(100.0, tIn * 100.0 / tElig)) : null;
                        return new CheckinBreakdownItem(entry.getKey(), typeNameMap.getOrDefault(entry.getKey(), entry.getKey()), tElig, tIn, tRate);
                    })
                    .sorted(Comparator.comparing(CheckinBreakdownItem::name, String.CASE_INSENSITIVE_ORDER))
                    .toList();

            List<CheckinFailedReasonItem> failedReasons = failedReasonByEvent.getOrDefault(e.getId(), Map.of()).entrySet().stream()
                    .map(en -> new CheckinFailedReasonItem(en.getKey(), en.getValue()))
                    .toList();

            allRows.add(new CheckinEventRow(
                    e.getId(), e.getTitle(), thumbnail(e), organizerNames(e), categoryName(e), statusName(e),
                    e.getStartTime(), e.getEndTime(), eligible, checked, remaining, rate, failed,
                    byShowtime, byType, failedReasons));
        }

        allRows.sort(checkinComparator(sort, dir));
        checkExportLimit(export, allRows.size(), "sự kiện");

        List<CheckinEventRow> byEventChart = allRows.stream()
                .filter(r -> r.eligibleTickets() > 0)
                .limit(10)
                .toList();

        Double overallRate = totalEligible > 0 ? round2(Math.min(100.0, totalCheckedIn * 100.0 / totalEligible)) : null;
        PageSlice<CheckinEventRow> paged = paginate(allRows, page, size, export);

        return new CheckinReportResponse(
                from, to, ZONE.getId(), Instant.now(), data.snapshotAt(),
                "COMPLETE", List.of(),
                data.hasFailedScanLogs(),
                hasGateData,
                includeUpcoming,
                hourlyMode ? "hour" : "day",
                new CheckinSummaryStats(totalEligible, totalCheckedIn, Math.max(0L, totalEligible - totalCheckedIn),
                        overallRate, totalFailed, excludedUpcoming),
                new CheckinPreviousStats(previousCheckedInPeriod),
                timeline,
                byEventChart,
                paged.rows(),
                paged.page(), paged.size(), allRows.size(), paged.totalPages(),
                buildOptions(reportableEvents, List.of(), List.of(), showtimeOptions, List.copyOf(gateSet)));
    }

    // =========================================================================
    // HELPERS
    // =========================================================================
    private List<Event> loadAllEvents() {
        try {
            return events.findAllForAdminReport();
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu sự kiện hiện không khả dụng", e);
        }
    }

    private Map<String, List<EventShowtime>> loadShowtimesMap(List<Event> reportableEvents) {
        if (reportableEvents.isEmpty()) return Map.of();
        try {
            List<String> ids = reportableEvents.stream().map(Event::getId).toList();
            List<Event> withShowtimes = events.findByIdInWithShowtimes(ids);
            if (withShowtimes == null) return Map.of();
            Map<String, List<EventShowtime>> map = new HashMap<>();
            for (Event e : withShowtimes) {
                map.put(e.getId(), e.getShowtimes() == null ? List.of() : e.getShowtimes());
            }
            return map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private ReportPaymentsResponse fetchReportPayments(String auth, Instant from, Instant to) {
        try {
            ReportPaymentsResponse res = payments.getReportPayments(auth, from, to);
            if (res == null || res.payments() == null) throw new IllegalStateException("Empty payment report");
            return res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Một nguồn dữ liệu báo cáo hiện không khả dụng", e);
        }
    }

    private FinancialReportResponse fetchFinancialReport(String auth, Instant from, Instant to) {
        try {
            FinancialReportResponse res = payments.getFinancialReport(auth, from, to);
            if (res == null || res.payments() == null) throw new IllegalStateException("Empty financial report");
            return res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu tài chính hiện không khả dụng", e);
        }
    }

    private List<ReportBookingFact> fetchReportFacts(String auth, List<String> bookingIds) {
        if (bookingIds.isEmpty()) return List.of();
        try {
            List<ReportBookingFact> facts = bookings.getReportFacts(auth, bookingIds);
            if (facts == null) throw new IllegalStateException("Empty booking facts");
            return facts;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu đơn hàng hiện không khả dụng", e);
        }
    }

    private List<AdminOrderReportRow> fetchAdminOrderReport(String auth, Instant from, Instant to) {
        try {
            List<AdminOrderReportRow> res = bookings.getAdminOrderReport(auth, from, to);
            return res == null ? List.of() : res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu đơn hàng hiện không khả dụng", e);
        }
    }

    private List<PaidItemReportRow> fetchPaidItems(String auth, Instant from, Instant to) {
        try {
            List<PaidItemReportRow> res = bookings.getAdminPaidItems(auth, from, to);
            return res == null ? List.of() : res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu vé bán hiện không khả dụng", e);
        }
    }

    private InventoryReportResponse fetchTicketInventory() {
        try {
            InventoryReportResponse res = ticketReports.getInventory();
            if (res == null || res.items() == null) throw new IllegalStateException("Empty ticket inventory");
            return res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu tồn kho vé hiện không khả dụng", e);
        }
    }

    private CheckinReportDataResponse fetchCheckinData(Instant from, Instant to) {
        try {
            CheckinReportDataResponse res = ticketReports.getCheckinReportData(from, to);
            if (res == null) throw new IllegalStateException("Empty checkin report");
            return res;
        } catch (FeignException e) {
            throw translateFeignException(e);
        } catch (Exception e) {
            if (e instanceof ResponseStatusException rse) throw rse;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Nguồn dữ liệu check-in hiện không khả dụng", e);
        }
    }

    private ResponseStatusException translateFeignException(FeignException e) {
        HttpStatus sourceStatus = HttpStatus.resolve(e.status());
        if (sourceStatus == HttpStatus.FORBIDDEN || sourceStatus == HttpStatus.UNPROCESSABLE_ENTITY) {
            return new ResponseStatusException(sourceStatus, sourceStatus == HttpStatus.FORBIDDEN
                    ? "Bạn không có quyền truy cập nguồn dữ liệu báo cáo."
                    : "Dữ liệu trong kỳ vượt giới hạn tổng hợp. Vui lòng thu hẹp khoảng thời gian.", e);
        }
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Một nguồn dữ liệu báo cáo hiện không khả dụng", e);
    }

    private static void validatePeriodAndPage(LocalDate from, LocalDate to, int page, int size) {
        if (from == null || to == null || to.isBefore(from)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Khoảng ngày báo cáo không hợp lệ.");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Khoảng báo cáo tối đa là 366 ngày.");
        }
        if (page < 1 || !ALLOWED_PAGE_SIZES.contains(size)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Trang phải bắt đầu từ 1 và kích thước trang là 5, 10, 20 hoặc 50.");
        }
    }

    private static void checkExportLimit(boolean export, int total, String unit) {
        if (export && total > EXPORT_LIMIT) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Báo cáo vượt quá giới hạn 10.000 " + unit + ". Vui lòng thu hẹp bộ lọc trước khi xuất.");
        }
    }

    private static <T> PageSlice<T> paginate(List<T> allRows, int page, int size, boolean export) {
        int totalPages = export ? 1 : Math.max(1, (int) Math.ceil(allRows.size() / (double) size));
        int effectivePage = export ? 1 : Math.min(page, totalPages);
        int effectiveSize = export ? Math.max(allRows.size(), 1) : size;
        int start = export ? 0 : (int) Math.min(((long) effectivePage - 1) * size, allRows.size());
        int end = export ? allRows.size() : Math.min(start + size, allRows.size());
        return new PageSlice<>(allRows.subList(start, end), effectivePage, effectiveSize, totalPages);
    }

    private record PageSlice<T>(List<T> rows, int page, int size, int totalPages) {}

    private static List<Event> reportableEvents(List<Event> all) {
        return all.stream().filter(AdminAnalyticsReportService::isReportable).toList();
    }

    private static boolean isReportable(Event event) {
        return event.getEventStatus() == EventStatus.APPROVED
                || event.getEventStatus() == EventStatus.LIVE
                || event.getEventStatus() == EventStatus.COMPLETED;
    }

    private static boolean matchesEvent(Event e, String q, String categoryId, String organizerId,
                                        String status, String location, String eventId) {
        if (hasText(eventId) && !eventId.equals(e.getId())) return false;
        if (hasText(categoryId) && (e.getCategory() == null || !categoryId.equals(e.getCategory().getId()))) return false;
        if (hasText(organizerId) && organizers(e).stream().noneMatch(o -> organizerId.equals(o.getId()))) return false;
        if (hasText(status) && (e.getEventStatus() == null || !status.equalsIgnoreCase(e.getEventStatus().name()))) return false;
        if (hasText(location)) {
            String city = e.getCity() == null ? "" : e.getCity().trim();
            String loc = e.getLocationName() == null ? "" : e.getLocationName().trim();
            if (!location.equalsIgnoreCase(city) && !location.equalsIgnoreCase(loc)) return false;
        }
        if (hasText(q)) {
            String query = q.toLowerCase(Locale.ROOT);
            return contains(e.getTitle(), query) || contains(e.getId(), query)
                    || organizers(e).stream().anyMatch(o -> contains(o.getName(), query));
        }
        return true;
    }

    private static boolean hasEventStarted(Event event, List<EventShowtime> showtimes, String showtimeId, LocalDateTime now) {
        if (hasText(showtimeId)) {
            for (EventShowtime st : showtimes) {
                if (showtimeId.equals(st.getId()) && st.getStartTime() != null) {
                    return !st.getStartTime().isAfter(now);
                }
            }
        }
        if (event.getEventStatus() == EventStatus.LIVE || event.getEventStatus() == EventStatus.COMPLETED) return true;
        if (event.getStartTime() != null && !event.getStartTime().isAfter(now)) return true;
        return showtimes.stream().anyMatch(st -> st.getStartTime() != null && !st.getStartTime().isAfter(now));
    }

    private static Map<String, ReportBookingFact> deduplicateFacts(List<ReportBookingFact> facts, List<String> warnings) {
        Map<String, ReportBookingFact> map = new HashMap<>();
        boolean dup = false;
        for (ReportBookingFact f : facts) {
            if (f == null || f.bookingId() == null) continue;
            if (map.putIfAbsent(f.bookingId(), f) != null) dup = true;
        }
        if (dup) warnings.add("Đã bỏ qua dữ liệu đơn hàng bị trùng.");
        return map;
    }

    private static Map<String, ReportPayment> deduplicateReportPayments(List<ReportPayment> list, List<String> warnings) {
        Map<String, ReportPayment> map = new LinkedHashMap<>();
        boolean dup = false;
        for (ReportPayment p : list) {
            if (p == null || p.bookingId() == null || p.confirmedAt() == null) continue;
            if (map.putIfAbsent(p.bookingId(), p) != null) dup = true;
        }
        if (dup) warnings.add("Đã tính mỗi đơn hàng một lần do có thanh toán bị trùng.");
        return map;
    }

    private static OverviewSummary overviewSummary(List<Event> events, Map<String, SalesMetrics> metrics) {
        BigDecimal revenue = ZERO;
        long orders = 0, tickets = 0, withSales = 0;
        for (Event e : events) {
            SalesMetrics m = metrics.get(e.getId());
            if (m != null) {
                revenue = revenue.add(m.revenue);
                orders += m.orders;
                tickets += m.tickets;
                if (m.orders > 0) withSales++;
            }
        }
        return new OverviewSummary(revenue, orders, tickets, withSales);
    }

    private static OrdersSummary summarizeOrders(List<AdminOrderReportRow> list) {
        long paid = 0, pending = 0, cancelled = 0, expired = 0, refunded = 0;
        for (AdminOrderReportRow o : list) {
            switch (normalizeOrderGroup(o.status())) {
                case "PAID" -> paid++;
                case "PENDING" -> pending++;
                case "CANCELLED" -> cancelled++;
                case "EXPIRED" -> expired++;
                case "REFUNDED" -> refunded++;
            }
        }
        return new OrdersSummary(list.size(), paid, pending, cancelled + expired + refunded, cancelled, expired, refunded);
    }

    private static String normalizeOrderGroup(String status) {
        if (status == null) return "CANCELLED";
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "PAID", "CONFIRMED" -> "PAID";
            case "PENDING" -> "PENDING";
            case "EXPIRED" -> "EXPIRED";
            case "REFUNDED" -> "REFUNDED";
            default -> "CANCELLED";
        };
    }

    private static boolean isPaidBooking(String status) {
        return "PAID".equalsIgnoreCase(status) || "CONFIRMED".equalsIgnoreCase(status) || "REFUNDED".equalsIgnoreCase(status);
    }

    private static boolean isPaidOrderStatus(String status) {
        return "PAID".equalsIgnoreCase(status) || "CONFIRMED".equalsIgnoreCase(status);
    }

    private static boolean isCancelledOrRefundedStatus(String status) {
        return "CANCELLED".equalsIgnoreCase(status) || "EXPIRED".equalsIgnoreCase(status) || "REFUNDED".equalsIgnoreCase(status);
    }

    private static CommonOptions buildOptions(List<Event> reportable, List<String> paymentMethods,
                                              List<DependentOption> ticketTypes, List<DependentOption> showtimes,
                                              List<String> gates) {
        Map<String, String> categories = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, String> organizers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> statuses = new TreeSet<>();
        Set<String> locations = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        List<Option> events = new ArrayList<>();
        for (Event e : reportable) {
            if (e.getCategory() != null) categories.put(e.getCategory().getId(), e.getCategory().getName());
            organizers(e).forEach(o -> organizers.put(o.getId(), o.getName()));
            if (e.getEventStatus() != null) statuses.add(e.getEventStatus().name());
            if (hasText(e.getCity())) locations.add(e.getCity().trim());
            else if (hasText(e.getLocationName())) locations.add(e.getLocationName().trim());
            events.add(new Option(e.getId(), e.getTitle() == null ? e.getId() : e.getTitle()));
        }
        events.sort(Comparator.comparing(Option::name, String.CASE_INSENSITIVE_ORDER));
        return new CommonOptions(
                categories.entrySet().stream().map(e -> new Option(e.getKey(), e.getValue())).toList(),
                organizers.entrySet().stream().map(e -> new Option(e.getKey(), e.getValue())).toList(),
                List.copyOf(statuses),
                events,
                List.copyOf(locations),
                paymentMethods,
                ticketTypes,
                showtimes,
                gates);
    }

    // Comparators
    private static Comparator<OverviewEventRow> overviewComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<OverviewEventRow> c = switch (safeSort(sort)) {
            case "orders" -> Comparator.comparingLong(OverviewEventRow::orders);
            case "tickets" -> Comparator.comparingLong(OverviewEventRow::tickets);
            case "title" -> Comparator.comparing(r -> safeTitle(r.title()), String.CASE_INSENSITIVE_ORDER);
            case "status" -> Comparator.comparing(r -> safeTitle(r.status()), String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(OverviewEventRow::revenue);
        };
        if (!asc && !"title".equalsIgnoreCase(sort)) c = c.reversed();
        else if (!asc && "title".equalsIgnoreCase(sort) && "desc".equalsIgnoreCase(dir)) c = c.reversed();
        return c.thenComparing(OverviewEventRow::eventId);
    }

    private static Comparator<RevenueEventRow> revenueComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<RevenueEventRow> c = switch (safeSort(sort)) {
            case "refundAmount" -> Comparator.comparing(RevenueEventRow::refundAmount);
            case "netRevenue" -> Comparator.comparing(RevenueEventRow::netRevenue);
            case "platformFee" -> Comparator.comparingLong(r -> r.platformFee() == null ? -1L : r.platformFee());
            case "title" -> Comparator.comparing(r -> safeTitle(r.title()), String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(RevenueEventRow::grossRevenue);
        };
        if (!asc) c = c.reversed();
        return c.thenComparing(RevenueEventRow::eventId);
    }

    private static Comparator<TicketSalesRow> ticketsComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<TicketSalesRow> c = switch (safeSort(sort)) {
            case "eventTitle" -> Comparator.comparing(r -> safeTitle(r.eventTitle()), String.CASE_INSENSITIVE_ORDER);
            case "tierName" -> Comparator.comparing(r -> safeTitle(r.tierName()), String.CASE_INSENSITIVE_ORDER);
            case "price" -> Comparator.comparingDouble(TicketSalesRow::price);
            case "openedQuantity" -> Comparator.comparingLong(TicketSalesRow::openedQuantity);
            case "availableQuantity" -> Comparator.comparingInt(TicketSalesRow::availableQuantity);
            case "heldQuantity" -> Comparator.comparingInt(TicketSalesRow::heldQuantity);
            case "salesRate" -> Comparator.comparingDouble(r -> r.salesRate() == null ? -1.0 : r.salesRate());
            default -> Comparator.comparingLong(TicketSalesRow::soldQuantity);
        };
        if (!asc) c = c.reversed();
        return c.thenComparing(TicketSalesRow::eventId).thenComparing(TicketSalesRow::ticketTypeId);
    }

    private static Comparator<OrderReportRow> ordersComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<OrderReportRow> c = switch (safeSort(sort)) {
            case "bookingCode" -> Comparator.comparing(r -> safeTitle(r.bookingCode()), String.CASE_INSENSITIVE_ORDER);
            case "customerName" -> Comparator.comparing(r -> safeTitle(r.customerName()), String.CASE_INSENSITIVE_ORDER);
            case "totalAmount" -> Comparator.comparingDouble(OrderReportRow::totalAmount);
            case "tickets" -> Comparator.comparingLong(OrderReportRow::tickets);
            case "status" -> Comparator.comparing(r -> safeTitle(r.status()), String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(r -> r.createdAt() == null ? Instant.EPOCH : r.createdAt());
        };
        if (!asc) c = c.reversed();
        return c.thenComparing(OrderReportRow::bookingId);
    }

    private static Comparator<EventComparisonRow> eventsComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<EventComparisonRow> c = switch (safeSort(sort)) {
            case "title" -> Comparator.comparing(r -> safeTitle(r.title()), String.CASE_INSENSITIVE_ORDER);
            case "orders" -> Comparator.comparingLong(EventComparisonRow::orders);
            case "tickets" -> Comparator.comparingLong(EventComparisonRow::tickets);
            case "salesRate" -> Comparator.comparingDouble(r -> r.salesRate() == null ? -1.0 : r.salesRate());
            case "startTime" -> Comparator.comparing(r -> r.startTime() == null ? LocalDateTime.MIN : r.startTime());
            case "status" -> Comparator.comparing(r -> safeTitle(r.status()), String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(EventComparisonRow::revenue);
        };
        if (!asc) c = c.reversed();
        return c.thenComparing(EventComparisonRow::eventId);
    }

    private static Comparator<CheckinEventRow> checkinComparator(String sort, String dir) {
        boolean asc = "asc".equalsIgnoreCase(dir);
        Comparator<CheckinEventRow> c = switch (safeSort(sort)) {
            case "title" -> Comparator.comparing(r -> safeTitle(r.title()), String.CASE_INSENSITIVE_ORDER);
            case "eligibleTickets" -> Comparator.comparingLong(CheckinEventRow::eligibleTickets);
            case "checkedInTickets" -> Comparator.comparingLong(CheckinEventRow::checkedInTickets);
            case "notCheckedInTickets" -> Comparator.comparingLong(CheckinEventRow::notCheckedInTickets);
            case "failedScans" -> Comparator.comparingLong(CheckinEventRow::failedScans);
            default -> Comparator.comparingDouble(r -> r.checkinRate() == null ? -1.0 : r.checkinRate());
        };
        if (!asc) c = c.reversed();
        return c.thenComparing(CheckinEventRow::eventId);
    }

    private static String safeSort(String sort) { return sort == null ? "" : sort.trim(); }
    private static String safeTitle(String title) { return title == null ? "" : title; }
    private static boolean hasText(String value) { return value != null && !value.isBlank(); }
    private static boolean contains(String value, String query) { return value != null && value.toLowerCase(Locale.ROOT).contains(query); }
    private static String thumbnail(Event e) { return hasText(e.getThumbnailUrl()) ? e.getThumbnailUrl() : e.getBannerUrl(); }
    private static String categoryName(Event e) { return e.getCategory() == null || e.getCategory().getName() == null ? "" : e.getCategory().getName(); }
    private static String statusName(Event e) { return e.getEventStatus() == null ? "" : e.getEventStatus().name(); }
    private static List<EventOrganizer> organizers(Event e) { return e.getOrganizers() == null ? List.of() : e.getOrganizers(); }
    private static String organizerNames(Event e) {
        return organizers(e).stream().map(EventOrganizer::getName).filter(Objects::nonNull)
                .sorted(String.CASE_INSENSITIVE_ORDER).collect(Collectors.joining(", "));
    }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    private static final class SalesMetrics {
        BigDecimal revenue = ZERO;
        long orders;
        long tickets;
        void add(BigDecimal amount, long ticketCount) { revenue = revenue.add(amount); orders++; tickets += ticketCount; }
    }

    private static final class CategoryAccumulator {
        final String id;
        final String name;
        BigDecimal gross = ZERO;
        BigDecimal net = ZERO;
        CategoryAccumulator(String id, String name) { this.id = id; this.name = name; }
        void add(BigDecimal g, BigDecimal n) { gross = gross.add(g); net = net.add(n); }
    }

    private static final class CategoryCountAcc {
        final String id;
        final String name;
        long count;
        CategoryCountAcc(String id, String name) { this.id = id; this.name = name; }
    }
}
