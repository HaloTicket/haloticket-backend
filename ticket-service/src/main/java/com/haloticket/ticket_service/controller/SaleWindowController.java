package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.authz.EventAccessClient;
import com.haloticket.ticket_service.enums.TicketTypeStatus;
import com.haloticket.ticket_service.entity.TicketType;
import java.util.stream.Collectors;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import com.haloticket.ticket_service.util.TicketQuantities;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
public class SaleWindowController {
    private final TicketTypeRepository types;
    private final EventAccessClient access;

    record Window(String eventId, String showtimeId, LocalDateTime startSaleDate, LocalDateTime endSaleDate,
                  Double price, int available) {}

    @PostMapping("/api/tickets/types/sale-windows")
    List<Window> windows(@RequestHeader(value="X-Internal-Token",required=false) String token,
                         @RequestBody List<String> ids) {
        if (!access.isInternal(token)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (ids.isEmpty() || ids.size() > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return types.findByEventIdIn(ids).stream().collect(Collectors.groupingBy(TicketType::getEventId))
            .values().stream().flatMap(rows -> TicketType.visibleForEvent(rows).stream())
            .filter(t -> t.getTicketTypeStatus() == TicketTypeStatus.ACTIVE)
            .map(t -> new Window(t.getEventId(), t.hasShowtime() ? t.getShowtimeId() : null, t.getStartSaleDate(), t.getEndSaleDate(),
                Boolean.TRUE.equals(t.getIsFree()) ? Double.valueOf(0) : t.getPrice(),
                t.getTotalQuantity() == null ? 0 : TicketQuantities.available(t.getTotalQuantity(), t.getReservedQuantity()))).toList();
    }
}
