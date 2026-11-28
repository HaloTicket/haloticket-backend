package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.ApiResponse;
import com.haloticket.event_service.blog.dto.BlogDtos.MediaUploadResponse;
import com.haloticket.event_service.blog.dto.BlogDtos.MediaUrlResponse;
import com.haloticket.event_service.blog.service.BlogCallerResolver;
import com.haloticket.event_service.blog.service.BlogMediaService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * Endpoint tải và tra cứu ảnh Blog trên S3 công khai dùng chung cho khu vực quản trị (BTC & Admin).
 */
@RestController
@RequiredArgsConstructor
public class BlogMediaController {

    private final BlogCallerResolver callers;
    private final BlogMediaService mediaService;

    @PostMapping(value = "/api/organizer/blog/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<MediaUploadResponse>> uploadOrganizer(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "kind", defaultValue = "content") String kind) {
        MediaUploadResponse uploaded = mediaService.upload(callers.organizer(authorization), false, file, kind);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(uploaded));
    }

    @GetMapping("/api/organizer/blog/media/{mediaId}/url")
    public ResponseEntity<ApiResponse<MediaUrlResponse>> organizerUrl(
            @RequestHeader("Authorization") String authorization,
            @PathVariable String mediaId) {
        return ResponseEntity.ok(ApiResponse.ok(mediaService.managementUrl(callers.organizer(authorization), false, mediaId)));
    }

    @PostMapping(value = "/api/admin/blog/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<MediaUploadResponse>> uploadAdmin(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "kind", defaultValue = "content") String kind) {
        MediaUploadResponse uploaded = mediaService.upload(callers.admin(authorization), true, file, kind);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(uploaded));
    }

    @GetMapping("/api/admin/blog/media/{mediaId}/url")
    public ResponseEntity<ApiResponse<MediaUrlResponse>> adminUrl(
            @RequestHeader("Authorization") String authorization,
            @PathVariable String mediaId) {
        return ResponseEntity.ok(ApiResponse.ok(mediaService.managementUrl(callers.admin(authorization), true, mediaId)));
    }
}
