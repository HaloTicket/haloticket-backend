package com.haloticket.marketplace_service.controller;

import com.haloticket.marketplace_service.dto.AdminTransferDtos.*;
import com.haloticket.marketplace_service.service.AdminTransferModerationService;
import com.haloticket.marketplace_service.service.AdminTransferQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/marketplace/admin/transfers")
@RequiredArgsConstructor
public class AdminTransferController {
    private final AdminTransferQueryService query;
    private final AdminTransferModerationService moderation;
    private final com.haloticket.marketplace_service.service.AdminTransferImpactService impact;

    @PostMapping("/policy-impact")
    public PolicyImpact policyImpact(Authentication auth, @RequestBody PolicyDraft draft) {
        return impact.estimate(token(auth), draft);
    }

    @GetMapping("/overview")
    public Overview overview(Authentication auth, @ModelAttribute Filter filter,
                             @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "10") int size) {
        return query.overview(filter, page, size, token(auth));
    }

    @GetMapping("/listings")
    public Results<Listing> listings(Authentication auth, @ModelAttribute Filter filter,
                                     @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "10") int size) {
        return query.listings(filter, page, size, token(auth));
    }

    @GetMapping("/listings/{id}")
    public Listing listing(Authentication auth, @PathVariable String id) {
        return query.listing(id, token(auth));
    }

    @GetMapping("/gifts")
    public Results<Gift> gifts(Authentication auth, @ModelAttribute Filter filter,
                               @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "10") int size) {
        return query.gifts(filter, page, size, token(auth));
    }

    @GetMapping("/gifts/{id}")
    public Gift gift(Authentication auth, @PathVariable String id) {
        return query.gift(id, token(auth));
    }

    @GetMapping("/issues")
    public Results<Issue> issues(Authentication auth, @ModelAttribute Filter filter,
                                 @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "10") int size) {
        return query.issues(filter, page, size, token(auth));
    }

    @GetMapping("/issues/count")
    public IssueCount count(Authentication auth) {
        return new IssueCount(query.issueCount(token(auth)));
    }

    @GetMapping("/issues/{id}")
    public Issue issue(Authentication auth, @PathVariable String id) {
        return query.issue(id, token(auth));
    }

    @PostMapping("/listings/{id}/pause")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void pause(Authentication auth, @PathVariable String id, @RequestBody Action request) {
        moderation.moderateListing(actor(auth), id, request.reason(), true);
    }

    @PostMapping("/listings/{id}/remove")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(Authentication auth, @PathVariable String id, @RequestBody Action request) {
        moderation.moderateListing(actor(auth), id, request.reason(), false);
    }

    @PostMapping("/gifts/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(Authentication auth, @PathVariable String id, @RequestBody Action request) {
        moderation.cancelGift(actor(auth), id, request.reason());
    }

    @PostMapping("/issues/{id}/review")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void review(Authentication auth, @PathVariable String id, @RequestBody Action request) {
        moderation.review(actor(auth), id, request.status(), request.reason());
    }

    private static String token(Authentication auth) {
        AdminListingController.requireAdmin(auth);
        return "Bearer " + ((JwtAuthenticationToken) auth).getToken().getTokenValue();
    }

    private static String actor(Authentication auth) {
        AdminListingController.requireAdmin(auth);
        return ((JwtAuthenticationToken) auth).getToken().getSubject();
    }
}
