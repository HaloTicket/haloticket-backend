package com.haloticket.marketplace_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(name = "ticket-service", contextId = "adminTransferTicket", path = "/api/internal/tickets")
public interface AdminTransferTicketClient {
    @GetMapping("/{ticketId}/transfer-snapshot")
    Snapshot snapshot(@RequestHeader("X-Transfer-Service-Token") String token, @PathVariable("ticketId") String ticketId);

    record Snapshot(String ticketId, String ownerId, String status, String showtimeId, int giftTransferCount) {}
}
