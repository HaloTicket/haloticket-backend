package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.ApiResponse;
import com.haloticket.event_service.blog.dto.BlogDtos.Term;
import com.haloticket.event_service.blog.dto.BlogDtos.TermRequest;
import com.haloticket.event_service.blog.service.BlogCallerResolver;
import com.haloticket.event_service.blog.service.BlogTaxonomyService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/organizer/blog/tags")
@RequiredArgsConstructor
public class OrganizerBlogTagController {
    private final BlogCallerResolver callers;
    private final BlogTaxonomyService taxonomy;

    @PostMapping
    public ResponseEntity<ApiResponse<Term>> createOrReuse(@RequestHeader("Authorization") String authorization,
                                                          @RequestBody TermRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.createOrganizerTag(callers.organizer(authorization), request.name())));
    }
}
