package com.haloticket.event_service.event.controller;

import com.haloticket.event_service.event.entity.SaleReminder;
import com.haloticket.event_service.event.repository.SaleReminderRepository;
import com.haloticket.event_service.event.service.*;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import com.haloticket.event_service.shared.authz.CallerIds;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/events")
@RequiredArgsConstructor
public class SaleController {
    private final SaleCatalog catalog;
    private final SaleReminderRepository reminders;
    private final CallerIds callers;

    @GetMapping("/sale-openings")
    SaleCatalog.Feed feed() { return catalog.feed(); }

    public record State(Instant serverTime, SaleWindow sale) {}
    @GetMapping("/{id}/sale-window")
    State window(@PathVariable String id) {
        var sale = catalog.lookup(List.of(id)).stream().findFirst().orElse(null);
        return new State(Instant.now(), sale);
    }

    @GetMapping("/{id}/sale-reminder")
    boolean subscribed(@PathVariable String id, @RequestHeader("Authorization") String authorization) {
        return reminders.existsById(id + ":" + callers.userId(authorization));
    }

    @PutMapping("/{id}/sale-reminder")
    boolean subscribe(@PathVariable String id, @RequestHeader("Authorization") String authorization) {
        var sale = window(id).sale();
        if (sale == null || sale.open() || !sale.opensAt().isAfter(Instant.now()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SALE_NOT_UPCOMING");
        var row = new SaleReminder(id, callers.userId(authorization), sale.opensAt(), Instant.now());
        reminders.subscribe(row.getId(), row.getEventId(), row.getUserId(), row.getOpensAt(), row.getCheckAt());
        return true;
    }

    @DeleteMapping("/{id}/sale-reminder")
    boolean cancel(@PathVariable String id, @RequestHeader("Authorization") String authorization) {
        reminders.deleteById(id + ":" + callers.userId(authorization));
        return false;
    }
}
