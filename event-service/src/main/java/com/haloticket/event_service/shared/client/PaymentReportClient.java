package com.haloticket.event_service.shared.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Client Feign gọi payment-service để lấy dữ liệu thanh toán phục vụ báo cáo của quản trị viên. */
@FeignClient(name = "payment-service", contextId = "paymentReportClient", path = "/api/payments")
public interface PaymentReportClient {
    /**
     * Lấy danh sách thanh toán đã xác nhận trong khoảng thời gian cho báo cáo quản trị.
     * @param authorization header {@code Authorization} chứa JWT của người gọi, được chuyển tiếp nguyên trạng
     * @param from thời điểm bắt đầu của khoảng cần lấy
     * @param to thời điểm kết thúc của khoảng cần lấy
     * @return các khoản thanh toán cùng số bản ghi thiếu mốc xác nhận
     */
    @GetMapping("/admin/report-payments")
    ReportPaymentsResponse getReportPayments(@RequestHeader("Authorization") String authorization,
            @RequestParam("from") Instant from, @RequestParam("to") Instant to);

    /** Lấy dữ liệu tài chính chi tiết: thanh toán kèm phương thức, hoàn tiền đã hoàn tất và đối soát đã xác nhận. */
    @GetMapping("/admin/report-financials")
    FinancialReportResponse getFinancialReport(@RequestHeader("Authorization") String authorization,
            @RequestParam("from") Instant from, @RequestParam("to") Instant to);

    record FinancialPaymentItem(String bookingId, String paymentId, Instant confirmedAt, BigDecimal revenue,
                                String method, String status) {}
    record RefundFactItem(String refundId, String paymentId, String bookingId, BigDecimal amount, Instant refundedAt) {}
    record ReconciliationItem(String eventId, Long grossCollected, Long platformFees, Long refunds,
                              Long heldAmount, Instant confirmedAt) {}
    record FinancialReportResponse(List<FinancialPaymentItem> payments, List<RefundFactItem> refunds,
                                   List<ReconciliationItem> reconciliations, long missingTimestampCount,
                                   long undatedRefundCount) {}
}
