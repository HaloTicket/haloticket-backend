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
    public ResponseEntity<Void> rejectStandaloneOrganizationCreation() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .allow(org.springframework.http.HttpMethod.GET).build();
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
    public ResponseEntity<InvitationItem> addMember(
            @PathVariable String organizerId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody MemberAddRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(organizerService.addMember(organizerId, authorization, request));
    }

    @GetMapping("/{organizerId}/invitations")
    public List<InvitationItem> listInvitations(@PathVariable String organizerId, @RequestHeader("Authorization") String authorization) {
        return organizerService.listInvitations(organizerId, authorization);
    }

    @GetMapping("/{organizerId}/invitations/{inviteId}")
    public InvitationItem invitation(@PathVariable String organizerId, @PathVariable String inviteId,
                                     @RequestHeader("Authorization") String authorization) {
        return organizerService.viewInvitation(organizerId, inviteId, authorization);
    }

    @PostMapping("/{organizerId}/invitations/{inviteId}/respond")
    public InvitationItem respond(@PathVariable String organizerId, @PathVariable String inviteId, @RequestParam boolean accept,
                                   @RequestHeader("Authorization") String authorization) {
        return organizerService.respondToInvitation(organizerId, inviteId, authorization, accept);
    }

    @PostMapping("/{organizerId}/invitations/{inviteId}/manage")
    public InvitationItem manage(@PathVariable String organizerId, @PathVariable String inviteId, @RequestParam boolean resend,
                                  @RequestHeader("Authorization") String authorization) {
        return organizerService.manageInvitation(organizerId, inviteId, authorization, resend);
    }

    @GetMapping("/{organizerId}/members/{memberId}/assignments")
    public List<EventAssignmentItem> listAssignments(@PathVariable String organizerId, @PathVariable String memberId,
                                                     @RequestHeader("Authorization") String authorization) {
        return organizerService.listAssignments(organizerId, memberId, authorization);
    }

    @PutMapping("/{organizerId}/members/{memberId}/assignments/{eventId}")
    public ResponseEntity<Void> changeAssignment(@PathVariable String organizerId, @PathVariable String memberId,
                                                  @PathVariable String eventId, @RequestBody EventAssignmentRequest request,
                                                  @RequestHeader("Authorization") String authorization) {
        organizerService.setAssignment(organizerId, memberId, eventId, authorization, request.role());
        return ResponseEntity.noContent().build();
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
