package com.haloticket.event_service.event.controller;

import com.haloticket.event_service.event.dto.PayoutEventMetadata;
import com.haloticket.event_service.event.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/events/admin/payout-metadata")
@RequiredArgsConstructor
public class AdminPayoutEventMetadataController {
    private final EventRepository events;

    @PostMapping
    public List<PayoutEventMetadata> findMetadata(@RequestBody Set<String> ids) {
        if (ids.size() > 500 || ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event identifier batch");
        }
        return ids.isEmpty() ? List.of() : events.findPayoutMetadata(ids);
    }
}
