package com.haloticket.marketplace_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(name = "payment-service", contextId = "adminTransferPayment", path = "/api/payments/admin/transactions")
public interface AdminTransferPaymentClient {
    @GetMapping("/{paymentId}/evidence")
    Evidence evidence(@RequestHeader("Authorization") String token, @PathVariable("paymentId") String paymentId);

    record Evidence(String bookingId, String status, String method) {}
}
