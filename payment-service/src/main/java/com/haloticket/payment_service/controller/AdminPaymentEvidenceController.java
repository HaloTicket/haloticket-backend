package com.haloticket.payment_service.controller;

import com.haloticket.payment_service.enums.PaymentMethod;
import com.haloticket.payment_service.enums.PaymentStatus;
import com.haloticket.payment_service.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/payments/admin/transactions")
@RequiredArgsConstructor
public class AdminPaymentEvidenceController {
    private final PaymentRepository repository;

    public record Evidence(String bookingId, PaymentStatus status, PaymentMethod method) {}

    @GetMapping("/{paymentId}/evidence")
    public Evidence evidence(@PathVariable String paymentId) {
        return repository.findById(paymentId).map(payment -> new Evidence(payment.getBookingId(), payment.getStatus(), payment.getMethod()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND"));
    }
}
