package com.haloticket.event_service.transfer.controller;

import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse.Impact;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse.Update;
import com.haloticket.event_service.transfer.service.PlatformTransferPolicyService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/events/transfer-platform-policy")
@RequiredArgsConstructor
public class PlatformTransferPolicyController {
    private final PlatformTransferPolicyService policies;

    @GetMapping
    public PlatformTransferPolicyResponse get() {
        return policies.get();
    }

    @PostMapping("/impact")
    public Impact impact(@RequestBody Update request) {
        return policies.impact(request);
    }

    @PutMapping
    public PlatformTransferPolicyResponse update(@RequestBody Update request,
                                                 @RequestHeader("Authorization") String authorization) {
        return policies.update(request, authorization);
    }
}
