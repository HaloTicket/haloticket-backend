package com.haloticket.event_service.organizer.controller;

import com.haloticket.event_service.organizer.dto.OrganizerDtos.PublicEventsPage;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.PublicPostsPage;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.PublicProfile;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.DirectoryItem;
import com.haloticket.event_service.organizer.dto.OrganizerDtos.FollowState;
import com.haloticket.event_service.organizer.service.OrganizerFollowService;
import com.haloticket.event_service.organizer.service.OrganizerService;
import com.haloticket.event_service.shared.authz.CallerIds;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
/** API công khai cho hồ sơ Ban tổ chức và danh sách sự kiện của Ban tổ chức. */
@RestController
@RequestMapping("/api/organizers")
@RequiredArgsConstructor
public class PublicOrganizerController {

    private final OrganizerService organizerService;
    private final OrganizerFollowService follows;
    private final CallerIds callers;

    @GetMapping("/directory")
    public List<DirectoryItem> directory(@RequestParam(defaultValue = "100") int limit) {
        return organizerService.getDirectory(limit);
    }

    @GetMapping("/{idOrSlug}/follow")
    public FollowState followState(@PathVariable String idOrSlug, @RequestHeader("Authorization") String authorization) {
        return follows.state(idOrSlug, callers.userId(authorization));
    }

    @PutMapping("/{idOrSlug}/follow")
    public FollowState follow(@PathVariable String idOrSlug, @RequestHeader("Authorization") String authorization) {
        return follows.setFollowing(idOrSlug, callers.userId(authorization), true);
    }

    @DeleteMapping("/{idOrSlug}/follow")
    public FollowState unfollow(@PathVariable String idOrSlug, @RequestHeader("Authorization") String authorization) {
        return follows.setFollowing(idOrSlug, callers.userId(authorization), false);
    }

    @GetMapping("/{idOrSlug}/profile")
    public ResponseEntity<PublicProfile> getPublicProfile(@PathVariable String idOrSlug) {
        return ResponseEntity.ok(organizerService.getPublicProfile(idOrSlug));
    }

    @GetMapping("/{idOrSlug}/events")
    public ResponseEntity<PublicEventsPage> getPublicEvents(
            @PathVariable String idOrSlug,
            @RequestParam(defaultValue = "all") String scope,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "12") int pageSize) {
        return ResponseEntity.ok(organizerService.getPublicEvents(idOrSlug, scope, page, pageSize));
    }

    @GetMapping("/{idOrSlug}/posts")
    public ResponseEntity<PublicPostsPage> getPublicPosts(
            @PathVariable String idOrSlug,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "9") int pageSize) {
        return ResponseEntity.ok(organizerService.getPublicPosts(idOrSlug, page, pageSize));
    }
}
