package com.haloticket.payment_service.controller;

import com.haloticket.payment_service.service.CassoVerification;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class CassoVerificationController {
    private final CassoVerification verification;

    @PostMapping("/api/payouts/organizer/payout-account/verify-casso")
    public ResponseEntity<?> verify(@RequestHeader("Authorization") String authorization) {
        try {
            verification.verify(authorization);
            return ResponseEntity.ok(Map.of("status", "VERIFIED"));
        } catch (ResponseStatusException ex) {
            return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", ex.getReason()));
        }
    }
}
