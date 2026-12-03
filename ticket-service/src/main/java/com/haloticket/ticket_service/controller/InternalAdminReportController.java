package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.authz.EventAccessClient;
import com.haloticket.ticket_service.entity.TicketType;
import com.haloticket.ticket_service.enums.TicketStatus;
import com.haloticket.ticket_service.repository.CheckInAttemptRepository;
import com.haloticket.ticket_service.repository.CheckinRepository;
import com.haloticket.ticket_service.repository.TicketRepository;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * API nội bộ chỉ đọc phục vụ tổng hợp báo cáo Quản trị viên ở {@code event-service}:
 * tồn kho vé theo hạng vé và số liệu check-in toàn hệ thống. Bảo vệ bằng {@code X-Internal-Token}.
 */
@RestController
@RequestMapping("/api/internal/tickets/admin-reports")
@RequiredArgsConstructor
public class InternalAdminReportController {

    private static final String TOKEN_HEADER = "X-Internal-Token";
    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final List<TicketStatus> DOOR_STATUSES = List.of(
            TicketStatus.VALID,
            TicketStatus.USED,
            TicketStatus.LOCKED_FOR_RESALE,
            TicketStatus.LOCKED_FOR_TRANSFER);

    private final EventAccessClient eventAccess;
    private final TicketTypeRepository ticketTypeRepository;
    private final TicketRepository ticketRepository;
    private final CheckinRepository checkinRepository;
    private final CheckInAttemptRepository checkInAttemptRepository;

    private void requireInternal(String token) {
        if (!eventAccess.isInternal(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }

    /** Ảnh chụp tồn kho hiện tại của toàn bộ hạng vé để tính số lượng mở bán, giữ chỗ, khả dụng và đã phát hành. */
    @GetMapping("/inventory")
    @Transactional(readOnly = true)
    public InventoryReportResponse getInventory(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        requireInternal(token);

        Map<String, Long> issuedMap = new HashMap<>();
        for (Object[] row : ticketRepository.countPrimaryIssuedGroupedByTicketType()) {
            issuedMap.put((String) row[0], ((Number) row[1]).longValue());
        }
        Map<String, Long> revokedMap = new HashMap<>();
        for (Object[] row : ticketRepository.countPrimaryRevokedGroupedByTicketType()) {
            revokedMap.put((String) row[0], ((Number) row[1]).longValue());
        }

        List<TicketTypeInventoryRow> items = new ArrayList<>();
        for (TicketType tt : ticketTypeRepository.findAll()) {
            Integer rawInitial = tt.getInitialQuantity();
            Integer rawRemaining = tt.getTotalQuantity();
            int remaining = rawRemaining == null ? 0 : Math.max(0, rawRemaining);
            int held = tt.getReservedQuantity() == null ? 0 : Math.max(0, tt.getReservedQuantity());
            long issued = issuedMap.getOrDefault(tt.getId(), 0L);
            long revoked = revokedMap.getOrDefault(tt.getId(), 0L);
            int available = Math.max(0, remaining - held);
            boolean initialKnown = rawInitial != null;
            long opened = initialKnown ? Math.max(0L, rawInitial.longValue()) : (remaining + issued);
            boolean discrepancy = (rawInitial != null && rawRemaining != null && Math.max(0, rawInitial - rawRemaining) != issued)
                    || (rawRemaining != null && rawRemaining < 0)
                    || (rawRemaining != null && held > rawRemaining);

            items.add(new TicketTypeInventoryRow(
                    tt.getId(),
                    tt.getEventId(),
                    tt.getShowtimeId(),
                    tt.getName(),
                    tt.getPrice() == null ? 0.0 : tt.getPrice(),
                    Boolean.TRUE.equals(tt.getIsFree()),
                    opened,
                    remaining,
                    held,
                    available,
                    issued,
                    revoked,
                    initialKnown,
                    discrepancy,
                    tt.getTicketTypeStatus() == null ? "ACTIVE" : tt.getTicketTypeStatus().name()));
        }
        return new InventoryReportResponse(Instant.now(), items);
    }

    /** Dữ liệu tổng hợp check-in và nhật ký quét theo khoảng thời gian [from, to). */
    @GetMapping("/checkin")
    @Transactional(readOnly = true)
    public CheckinReportDataResponse getCheckinReportData(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestParam Instant from,
            @RequestParam Instant to) {
        requireInternal(token);
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(732)) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Khoảng thời gian báo cáo không hợp lệ.");
        }

        LocalDateTime localFrom = LocalDateTime.ofInstant(from, REPORT_ZONE);
        LocalDateTime localTo = LocalDateTime.ofInstant(to, REPORT_ZONE);

        List<TicketEligibilityRow> eligibility = new ArrayList<>();
        for (Object[] row : ticketRepository.countCheckinEligibleGroupedByEventShowtimeAndType(DOOR_STATUSES)) {
            TicketStatus st = (TicketStatus) row[4];
            eligibility.add(new TicketEligibilityRow(
                    (String) row[0],
                    (String) row[1],
                    (String) row[2],
                    (String) row[3],
                    st == null ? "" : st.name(),
                    ((Number) row[5]).longValue()));
        }

        List<ValidCheckinCountRow> validCheckinCounts = new ArrayList<>();
        for (Object[] row : checkinRepository.countValidCheckinsGroupedByEventShowtimeAndType()) {
            validCheckinCounts.add(new ValidCheckinCountRow(
                    (String) row[0],
                    (String) row[1],
                    (String) row[2],
                    ((Number) row[3]).longValue()));
        }

        List<CheckinTimestampRow> checkinsInRange = new ArrayList<>();
        for (Object[] row : checkinRepository.findValidCheckinEventsInRange(localFrom, localTo)) {
            LocalDateTime checkedInAt = (LocalDateTime) row[5];
            checkinsInRange.add(new CheckinTimestampRow(
                    (String) row[0],
                    (String) row[1],
                    (String) row[2],
                    (String) row[3],
                    (String) row[4],
                    checkedInAt == null ? null : checkedInAt.atZone(REPORT_ZONE).toInstant(),
                    (String) row[6]));
        }

        List<FailedAttemptSummaryRow> failedSummary = new ArrayList<>();
        for (Object[] row : checkInAttemptRepository.countFailedAttemptsInRange(localFrom, localTo)) {
            failedSummary.add(new FailedAttemptSummaryRow(
                    (String) row[0],
                    (String) row[1],
                    row[2] == null ? "" : row[2].toString(),
                    (String) row[3],
                    ((Number) row[4]).longValue()));
        }

        List<FailedAttemptEventRow> failedEvents = new ArrayList<>();
        for (Object[] row : checkInAttemptRepository.findFailedAttemptEventsInRange(localFrom, localTo)) {
            LocalDateTime attemptedAt = (LocalDateTime) row[0];
            failedEvents.add(new FailedAttemptEventRow(
                    attemptedAt == null ? null : attemptedAt.atZone(REPORT_ZONE).toInstant(),
                    (String) row[1],
                    (String) row[2],
                    row[3] == null ? "" : row[3].toString()));
        }

        boolean hasFailedScanLogs = !failedSummary.isEmpty() || checkInAttemptRepository.count() > 0;
        return new CheckinReportDataResponse(
                Instant.now(),
                eligibility,
                validCheckinCounts,
                checkinsInRange,
                failedSummary,
                failedEvents,
                hasFailedScanLogs);
    }

    public record TicketTypeInventoryRow(
            String ticketTypeId,
            String eventId,
            String showtimeId,
            String name,
            double price,
            boolean isFree,
            long openedQuantity,
            int remainingQuantity,
            int heldQuantity,
            int availableQuantity,
            long issuedQuantity,
            long revokedQuantity,
            boolean initialQuantityKnown,
            boolean hasStockDiscrepancy,
            String status) {}

    public record InventoryReportResponse(Instant snapshotAt, List<TicketTypeInventoryRow> items) {}

    public record TicketEligibilityRow(String eventId, String showtimeId, String ticketTypeId,
                                       String ticketTypeName, String status, long count) {}

    public record ValidCheckinCountRow(String eventId, String showtimeId, String ticketTypeId, long count) {}

    public record CheckinTimestampRow(String eventId, String showtimeId, String ticketId,
                                      String ticketTypeId, String ticketTypeName,
                                      Instant checkedInAt, String gate) {}

    public record FailedAttemptSummaryRow(String eventId, String showtimeId, String result,
                                          String deviceInfo, long count) {}

    public record FailedAttemptEventRow(Instant attemptedAt, String eventId, String showtimeId, String result) {}

    public record CheckinReportDataResponse(
            Instant snapshotAt,
            List<TicketEligibilityRow> eligibility,
            List<ValidCheckinCountRow> validCheckinCounts,
            List<CheckinTimestampRow> checkinsInRange,
            List<FailedAttemptSummaryRow> failedAttempts,
            List<FailedAttemptEventRow> failedEvents,
            boolean hasFailedScanLogs) {}
}
