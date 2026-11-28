package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * Organizer Center và Event Management Portal dùng chung API này (lọc theo
 * {@code eventId} cho ngữ cảnh quản trị sự kiện).
 * Định danh BTC luôn lấy từ token qua user-service; không tin organizerId,
 * authorId hay role do client truyền lên.
 */
@RestController
@RequestMapping("/api/organizer/blog/posts")
@RequiredArgsConstructor
public class OrganizerBlogController {
    private final BlogCallerResolver callers;
    private final BlogPostService posts;
    private final BlogManagementQueryService queries;

    @GetMapping
    public ResponseEntity<ApiResponse<SpringPage<ManagePost>>> list(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String revisionStatus,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String fromDate,
            @RequestParam(required = false) String toDate,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String direction,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        BlogActor actor = callers.organizer(authorization);
        var filter = new BlogManagementQueryService.Filter(q, enumOf(PostStatus.class, status),
                enumOf(RevisionStatus.class, revisionStatus),
                categoryId, eventId, sort, direction, null, null, dateOf(fromDate), dateOf(toDate));
        return ResponseEntity.ok(ApiResponse.ok(queries.organizerList(actor, filter, Math.max(page, 0), clamp(size))));
    }

    @GetMapping("/stats")
    public ResponseEntity<ApiResponse<Stats>> stats(@RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(ApiResponse.ok(queries.organizerStats(callers.organizer(authorization))));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ManagePost>> create(@RequestHeader("Authorization") String authorization,
            @RequestBody DraftRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(posts.create(callers.organizer(authorization), false, request)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<ManagePost>> get(@RequestHeader("Authorization") String authorization,
            @PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(queries.organizerGet(callers.organizer(authorization), id)));
    }

    @PatchMapping("/{id}/draft")
    public ResponseEntity<ApiResponse<ManagePost>> saveDraft(@RequestHeader("Authorization") String authorization,
            @PathVariable String id,
            @RequestBody DraftRequest request) {
        return ResponseEntity
                .ok(ApiResponse.ok(posts.updateDraft(callers.organizer(authorization), false, id, request)));
    }

    @PostMapping("/{id}/submit")
    public ResponseEntity<ApiResponse<ManagePost>> submit(@RequestHeader("Authorization") String authorization,
            @PathVariable String id,
            @RequestBody ActionRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.submit(callers.organizer(authorization), id, request)));
    }

    @PostMapping("/{id}/withdraw")
    public ResponseEntity<ApiResponse<ManagePost>> withdraw(@RequestHeader("Authorization") String authorization,
            @PathVariable String id,
            @RequestBody ActionRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.withdraw(callers.organizer(authorization), id, request)));
    }

    @PostMapping("/{id}/unpublish")
    public ResponseEntity<ApiResponse<ManagePost>> unpublish(@RequestHeader("Authorization") String authorization,
            @PathVariable String id,
            @RequestBody(required = false) ActionRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.unpublish(callers.organizer(authorization), false, id,
                request == null ? new ActionRequest(null, null, null) : request)));
    }

    @GetMapping("/{id}/revisions")
    public ResponseEntity<ApiResponse<List<Revision>>> revisions(@RequestHeader("Authorization") String authorization,
            @PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(queries.organizerRevisions(callers.organizer(authorization), id)));
    }

    @GetMapping({ "/{id}/audit", "/{id}/moderation-history" })
    public ResponseEntity<ApiResponse<List<AuditEntry>>> audit(@RequestHeader("Authorization") String authorization,
            @PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(queries.organizerAudit(callers.organizer(authorization), id)));
    }

    static int clamp(int size) {
        return Math.min(Math.max(size, 1), 100);
    }

    static <E extends Enum<E>> E enumOf(Class<E> type, String value) {
        if (value == null || value.isBlank())
            return null;
        try {
            return Enum.valueOf(type, value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_BAD_REQUEST",
                    "invalid " + type.getSimpleName() + ": " + value);
        }
    }

    static AuthorType authorType(String value) {
        return enumOf(AuthorType.class, value);
    }

    static LocalDate dateOf(String value) {
        if (value == null || value.isBlank())
            return null;
        try {
            return LocalDate.parse(value.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_BAD_REQUEST", "invalid date: " + value);
        }
    }
}
