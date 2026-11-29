package com.haloticket.event_service.organizer.controller;

import com.haloticket.event_service.organizer.dto.OrganizerDtos.*;
import com.haloticket.event_service.organizer.service.OrganizerService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** API quản lý Ban tổ chức và thành viên của người dùng trong Organizer Center. */
@RestController
@RequestMapping("/api/organizer/organizations")
@RequiredArgsConstructor
public class OrganizerManagementController {

    private final OrganizerService organizerService;

    @GetMapping
    public ResponseEntity<List<MyOrganizationItem>> listMyOrganizations(
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(organizerService.listMyOrganizations(authorization));
    }

    @PostMapping
    public ResponseEntity<MyOrganizationItem> createOrganization(
            @RequestHeader("Authorization") String authorization,
            @RequestBody OrganizationCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(organizerService.createOrganization(authorization, request));
    }

    @GetMapping("/{organizerId}")
    public ResponseEntity<MyOrganizationItem> getOrganizationDetail(
            @PathVariable String organizerId,
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(organizerService.getOrganizationDetail(organizerId, authorization));
    }

    @PatchMapping("/{organizerId}")
    public ResponseEntity<MyOrganizationItem> updateOrganization(
            @PathVariable String organizerId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody OrganizationUpdateRequest request) {
        return ResponseEntity.ok(organizerService.updateOrganization(organizerId, authorization, request));
    }

    @GetMapping("/{organizerId}/members")
    public ResponseEntity<List<MemberItem>> listMembers(
            @PathVariable String organizerId,
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(organizerService.listMembers(organizerId, authorization));
    }

    @PostMapping("/{organizerId}/members")
    public ResponseEntity<MemberItem> addMember(
            @PathVariable String organizerId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody MemberAddRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(organizerService.addMember(organizerId, authorization, request));
    }

    @PatchMapping("/{organizerId}/members/{memberId}")
    public ResponseEntity<MemberItem> updateMember(
            @PathVariable String organizerId,
            @PathVariable String memberId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody MemberUpdateRequest request) {
        return ResponseEntity.ok(organizerService.updateMember(organizerId, memberId, authorization, request));
    }

    @DeleteMapping("/{organizerId}/members/{memberId}")
    public ResponseEntity<Void> revokeMember(
            @PathVariable String organizerId,
            @PathVariable String memberId,
            @RequestHeader("Authorization") String authorization) {
        organizerService.revokeMember(organizerId, memberId, authorization);
        return ResponseEntity.noContent().build();
    }
}
