package com.haloticket.event_service.shared.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Instant;
import java.util.List;

/** Client Feign gọi API nội bộ thống kê vé & check-in của ticket-service, tự động đính kèm {@code X-Internal-Token}. */
@FeignClient(name = "ticket-service", contextId = "ticketAdminReportClient",
        path = "/api/internal/tickets/admin-reports", configuration = {InternalTokenFeignConfig.class})
public interface TicketAdminReportClient {

    @GetMapping("/inventory")
    InventoryReportResponse getInventory();

    @GetMapping("/checkin")
    CheckinReportDataResponse getCheckinReportData(@RequestParam("from") Instant from, @RequestParam("to") Instant to);

    record TicketTypeInventoryRow(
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

    record InventoryReportResponse(Instant snapshotAt, List<TicketTypeInventoryRow> items) {}

    record TicketEligibilityRow(String eventId, String showtimeId, String ticketTypeId,
                                String ticketTypeName, String status, long count) {}

    record ValidCheckinCountRow(String eventId, String showtimeId, String ticketTypeId, long count) {}

    record CheckinTimestampRow(String eventId, String showtimeId, String ticketId,
                               String ticketTypeId, String ticketTypeName,
                               Instant checkedInAt, String gate) {}

    record FailedAttemptSummaryRow(String eventId, String showtimeId, String result,
                                   String deviceInfo, long count) {}

    record FailedAttemptEventRow(Instant attemptedAt, String eventId, String showtimeId, String result) {}

    record CheckinReportDataResponse(
            Instant snapshotAt,
            List<TicketEligibilityRow> eligibility,
            List<ValidCheckinCountRow> validCheckinCounts,
            List<CheckinTimestampRow> checkinsInRange,
            List<FailedAttemptSummaryRow> failedAttempts,
            List<FailedAttemptEventRow> failedEvents,
            boolean hasFailedScanLogs) {}
}
