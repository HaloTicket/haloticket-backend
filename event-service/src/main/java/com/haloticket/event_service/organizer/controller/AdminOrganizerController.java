package com.haloticket.event_service.organizer.controller;

import com.haloticket.event_service.organizer.dto.AdminOrganizerDtos.*;
import com.haloticket.event_service.organizer.service.AdminOrganizerService;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.authz.EventAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/events/admin/organizers")
@RequiredArgsConstructor
public class AdminOrganizerController {
    private final AdminOrganizerService organizers;
    private final EventAccessService access;
    private final CallerIds callers;

    @GetMapping
    public List<Row> list() {
        access.requirePlatformAdmin();
        return organizers.list();
    }

    @GetMapping("/{id}")
    public Detail detail(@PathVariable String id) {
        access.requirePlatformAdmin();
        return organizers.detail(id);
    }

    @PostMapping("/{id}/suspend")
    public void suspend(@PathVariable String id, @RequestHeader("Authorization") String authorization,
                        @RequestBody Decision decision) {
        access.requirePlatformAdmin();
        organizers.changeStatus(id, callers.userId(authorization), decision, true);
    }

    @PostMapping("/{id}/restore")
    public void restore(@PathVariable String id, @RequestHeader("Authorization") String authorization,
                        @RequestBody Decision decision) {
        access.requirePlatformAdmin();
        organizers.changeStatus(id, callers.userId(authorization), decision, false);
    }
}
