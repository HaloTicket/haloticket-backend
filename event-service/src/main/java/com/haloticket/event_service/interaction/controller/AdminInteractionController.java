package com.haloticket.event_service.interaction.controller;

import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.service.ReportAndModerationService;
import com.haloticket.event_service.shared.authz.CallerIds;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/** Admin Console APIs cho kiểm duyệt đánh giá, bình luận, xử lý báo cáo vi phạm và xem audit logs. */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminInteractionController {

    private final ReportAndModerationService moderationService;
    private final CallerIds callers;

    @GetMapping("/interactions/reviews")
    public ResponseEntity<PageResult<AdminReviewItem>> listReviews(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean reportedOnly,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "DESC") String sortDirection,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return ResponseEntity.ok(moderationService.listAdminReviews(
                keyword, organizerId, eventId, rating, status, reportedOnly, dateFrom, dateTo, sortBy, sortDirection, page, pageSize));
    }

    @GetMapping("/interactions/comments")
    public ResponseEntity<PageResult<AdminCommentItem>> listComments(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean reportedOnly,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "DESC") String sortDirection,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return ResponseEntity.ok(moderationService.listAdminComments(
                keyword, targetType, status, reportedOnly, dateFrom, dateTo, sortDirection, page, pageSize));
    }

    @GetMapping("/interactions/reports")
    public ResponseEntity<PageResult<ReportItem>> listReports(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "true") boolean grouped,
            @RequestParam(defaultValue = "DESC") String sortDirection,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return ResponseEntity.ok(moderationService.listAdminReports(
                status, targetType, keyword, dateFrom, dateTo, grouped, sortDirection, page, pageSize));
    }

    @GetMapping("/interactions/summary")
    public ResponseEntity<AdminInteractionSummaryDto> getSummary() {
        return ResponseEntity.ok(moderationService.getAdminSummary());
    }

    @GetMapping("/interactions/{type}/{id}")
    public ResponseEntity<AdminInteractionDetail> getDetail(
            @PathVariable String type,
            @PathVariable String id) {
        return ResponseEntity.ok(moderationService.getAdminInteractionDetail(type, id));
    }

    @PatchMapping("/interactions/{type}/{id}/hide")
    public ResponseEntity<AdminInteractionDetail> hideInteraction(
            @PathVariable String type,
            @PathVariable String id,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ModerationActionRequest request) {
        return ResponseEntity.ok(moderationService.hideInteraction(
                type, id, callers.userId(authorization), request != null ? request.reason() : null));
    }

    @PatchMapping("/interactions/{type}/{id}/restore")
    public ResponseEntity<AdminInteractionDetail> restoreInteraction(
            @PathVariable String type,
            @PathVariable String id,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ModerationActionRequest request) {
        return ResponseEntity.ok(moderationService.restoreInteraction(
                type, id, callers.userId(authorization), request != null ? request.reason() : null));
    }

    @PostMapping("/reports/{reportId}/resolve")
    public ResponseEntity<ReportItem> resolveReport(
            @PathVariable String reportId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody ResolveReportRequest request) {
        return ResponseEntity.ok(moderationService.resolveReport(
                reportId, callers.userId(authorization), request));
    }

    @GetMapping("/interactions/{type}/{id}/audit-logs")
    public ResponseEntity<List<ModerationLogItem>> listAuditLogs(
            @PathVariable String type,
            @PathVariable String id) {
        return ResponseEntity.ok(moderationService.listAuditLogs(type, id));
    }
}
