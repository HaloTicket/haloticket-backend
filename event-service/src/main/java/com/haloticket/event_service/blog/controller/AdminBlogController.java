package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import com.haloticket.event_service.blog.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static com.haloticket.event_service.blog.controller.OrganizerBlogController.*;

/**
 * API quản trị Blog cho Admin: bài viết chính thức, kiểm duyệt phiên bản của BTC, bài viết nổi bật và danh mục/tag.
 * Cả Gateway và event-service đều yêu cầu ROLE_ADMIN cho {@code /api/admin/blog/**}, và từng phương thức đều xác thực lại Admin.
 */
@RestController
@RequestMapping("/api/admin/blog")
@RequiredArgsConstructor
public class AdminBlogController {
    private final BlogCallerResolver callers;
    private final BlogPostService posts;
    private final BlogManagementQueryService queries;
    private final BlogTaxonomyService taxonomy;
    private final BlogRiskService risk;

    // ----- posts ---------------------------------------------------------------------------------------------------------

    @GetMapping("/posts")
    public ResponseEntity<ApiResponse<SpringPage<ManagePost>>> list(@RequestHeader("Authorization") String authorization,
                                                                    @RequestParam(required = false) String q,
                                                                    @RequestParam(required = false) String status,
                                                                    @RequestParam(required = false) String revisionStatus,
                                                                    @RequestParam(required = false) String authorType,
                                                                    @RequestParam(required = false) String organizerId,
                                                                    @RequestParam(required = false) String categoryId,
                                                                    @RequestParam(required = false) String eventId,
                                                                    @RequestParam(required = false) String fromDate,
                                                                    @RequestParam(required = false) String toDate,
                                                                    @RequestParam(required = false) String sort,
                                                                    @RequestParam(required = false) String direction,
                                                                    @RequestParam(required = false) String riskLevel,
                                                                    @RequestParam(required = false) String riskStatus,
                                                                    @RequestParam(defaultValue = "0") int page,
                                                                    @RequestParam(defaultValue = "20") int size) {
        callers.admin(authorization);
        var filter = new BlogManagementQueryService.Filter(q, enumOf(PostStatus.class, status), enumOf(RevisionStatus.class, revisionStatus),
                categoryId, eventId, sort, direction, authorType(authorType), organizerId, dateOf(fromDate), dateOf(toDate),
                enumOf(RiskLevel.class, riskLevel), enumOf(RiskStatus.class, riskStatus));
        return ResponseEntity.ok(ApiResponse.ok(queries.adminList(filter, Math.max(page, 0), clamp(size))));
    }

    @GetMapping("/posts/stats")
    public ResponseEntity<ApiResponse<Stats>> stats(@RequestHeader("Authorization") String authorization) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(queries.adminStats()));
    }

    @PostMapping("/posts")
    public ResponseEntity<ApiResponse<ManagePost>> create(@RequestHeader("Authorization") String authorization, @RequestBody DraftRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(posts.create(callers.admin(authorization), true, request)));
    }

    @GetMapping("/posts/{id}")
    public ResponseEntity<ApiResponse<ManagePost>> get(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(queries.adminGet(id)));
    }

    @PatchMapping("/posts/{id}/draft")
    public ResponseEntity<ApiResponse<ManagePost>> saveDraft(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                             @RequestBody DraftRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.updateDraft(callers.admin(authorization), true, id, request)));
    }

    @PostMapping("/posts/{id}/publish")
    public ResponseEntity<ApiResponse<ManagePost>> publish(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                           @RequestBody ActionRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.publish(callers.admin(authorization), id, request)));
    }

    @PostMapping("/posts/{id}/taxonomy/detach")
    public ResponseEntity<ApiResponse<ManagePost>> detachTerms(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                               @RequestBody DetachTermsRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.detachTerms(callers.admin(authorization), id, request)));
    }

    @PostMapping("/posts/{id}/unpublish")
    public ResponseEntity<ApiResponse<ManagePost>> unpublish(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                             @RequestBody ActionRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.unpublish(callers.admin(authorization), true, id, request)));
    }

    @PatchMapping("/posts/{id}/featured")
    public ResponseEntity<ApiResponse<ManagePost>> featured(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                            @RequestBody FeaturedRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.setFeatured(callers.admin(authorization), id, request)));
    }

    @GetMapping("/posts/{id}/revisions")
    public ResponseEntity<ApiResponse<List<Revision>>> revisions(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(queries.adminRevisions(id)));
    }

    @GetMapping({"/posts/{id}/audit", "/posts/{id}/moderation-history"})
    public ResponseEntity<ApiResponse<List<AuditEntry>>> audit(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(queries.adminAudit(id)));
    }

    // ----- moderation ----------------------------------------------------------------------------------------------------

    @GetMapping("/moderation")
    public ResponseEntity<ApiResponse<SpringPage<ModerationItem>>> queue(@RequestHeader("Authorization") String authorization,
                                                                         @RequestParam(required = false) String q,
                                                                         @RequestParam(required = false) String categoryId,
                                                                         @RequestParam(required = false) BlogManagementQueryService.ModerationRequestType requestType,
                                                                         @RequestParam(required = false) String fromDate,
                                                                         @RequestParam(required = false) String toDate,
                                                                         @RequestParam(required = false) String sort,
                                                                         @RequestParam(defaultValue = "asc") String direction,
                                                                         @RequestParam(required = false) String riskLevel,
                                                                         @RequestParam(required = false) String riskStatus,
                                                                         @RequestParam(defaultValue = "0") int page,
                                                                         @RequestParam(defaultValue = "20") int size) {
        callers.admin(authorization);
        var filter = new BlogManagementQueryService.ModerationFilter(q, categoryId, requestType, sort, direction, dateOf(fromDate),
                dateOf(toDate), enumOf(RiskLevel.class, riskLevel), enumOf(RiskStatus.class, riskStatus));
        return ResponseEntity.ok(ApiResponse.ok(queries.moderationQueue(filter, Math.max(page, 0), clamp(size))));
    }

    @GetMapping("/moderation/{revisionId}")
    public ResponseEntity<ApiResponse<ModerationDetail>> moderationDetail(@RequestHeader("Authorization") String authorization,
                                                                          @PathVariable String revisionId) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(queries.moderationDetail(revisionId)));
    }

    @GetMapping("/moderation/{revisionId}/risk")
    public ResponseEntity<ApiResponse<Map<String, Object>>> riskDetail(@RequestHeader("Authorization") String authorization,
                                                                         @PathVariable String revisionId) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(risk.detail(revisionId)));
    }

    @PostMapping("/moderation/{revisionId}/risk")
    public ResponseEntity<ApiResponse<Map<String, Object>>> recheckRisk(@RequestHeader("Authorization") String authorization,
                                                                          @PathVariable String revisionId) {
        return ResponseEntity.accepted().body(new ApiResponse<>(202, "ACCEPTED", risk.recheck(revisionId, callers.admin(authorization))));
    }

    @PostMapping("/moderation/{revisionId}/approve")
    public ResponseEntity<ApiResponse<ManagePost>> approve(@RequestHeader("Authorization") String authorization, @PathVariable String revisionId,
                                                           @RequestBody ModerationRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.moderate(callers.admin(authorization), revisionId, true, request)));
    }

    @PostMapping("/moderation/{revisionId}/reject")
    public ResponseEntity<ApiResponse<ManagePost>> reject(@RequestHeader("Authorization") String authorization, @PathVariable String revisionId,
                                                          @RequestBody ModerationRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(posts.moderate(callers.admin(authorization), revisionId, false, request)));
    }

    // ----- taxonomy ------------------------------------------------------------------------------------------------------

    @GetMapping("/categories")
    public ResponseEntity<ApiResponse<List<CategoryAdmin>>> categories(@RequestHeader("Authorization") String authorization) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.listCategories()));
    }

    @PostMapping("/categories")
    public ResponseEntity<ApiResponse<CategoryAdmin>> createCategory(@RequestHeader("Authorization") String authorization, @RequestBody TermRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(taxonomy.createCategory(callers.admin(authorization).userId(), request)));
    }

    @PutMapping("/categories/{id}")
    public ResponseEntity<ApiResponse<CategoryAdmin>> updateCategory(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                                     @RequestBody TermRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.updateCategory(callers.admin(authorization).userId(), id, request)));
    }

    @PostMapping("/categories/{id}/move")
    public ResponseEntity<ApiResponse<List<CategoryAdmin>>> moveCategory(@RequestHeader("Authorization") String authorization,
                                                                         @PathVariable String id, @RequestParam String direction) {
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.moveCategory(callers.admin(authorization).userId(), id, direction)));
    }

    @DeleteMapping("/categories/{id}")
    public ResponseEntity<ApiResponse<Map<String, String>>> deleteCategory(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        taxonomy.deleteCategory(callers.admin(authorization).userId(), id);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("id", id)));
    }

    @GetMapping("/tags")
    public ResponseEntity<ApiResponse<List<TagAdmin>>> tags(@RequestHeader("Authorization") String authorization) {
        callers.admin(authorization);
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.listTagsAdmin()));
    }

    @PostMapping("/tags")
    public ResponseEntity<ApiResponse<TagAdmin>> createTag(@RequestHeader("Authorization") String authorization, @RequestBody TermRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(taxonomy.createTagAdmin(callers.admin(authorization).userId(), request)));
    }

    @PutMapping("/tags/{id}")
    public ResponseEntity<ApiResponse<TagAdmin>> updateTag(@RequestHeader("Authorization") String authorization, @PathVariable String id,
                                                           @RequestBody TermRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(taxonomy.updateTagAdmin(callers.admin(authorization).userId(), id, request)));
    }

    @DeleteMapping("/tags/{id}")
    public ResponseEntity<ApiResponse<Map<String, String>>> deleteTag(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        taxonomy.deleteTag(callers.admin(authorization).userId(), id);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("id", id)));
    }
}
