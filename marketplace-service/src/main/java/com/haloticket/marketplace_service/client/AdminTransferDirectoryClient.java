package com.haloticket.marketplace_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.Set;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.PolicyDraft;

@FeignClient(name = "event-service", contextId = "adminTransferDirectory", path = "/api/events")
public interface AdminTransferDirectoryClient {
    @GetMapping("/approvals")
    List<Event> events(@RequestHeader("Authorization") String token, @RequestParam("status") String status);

    @PostMapping("/transfer-platform-policy/impact")
    EventImpact impact(@RequestHeader("Authorization") String token, @RequestBody PolicyDraft draft);

    record Event(String id, String title, String primaryOrganizerId, String organizerName, List<Showtime> showtimes) {}
    record Showtime(String id, String name) {}
    record EventImpact(int affectedEvents, Set<String> affectedResaleEventIds, Set<String> affectedGiftEventIds) {}
}
