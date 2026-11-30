package com.haloticket.media_service.controller;

import com.haloticket.media_service.dto.request.PresignUploadRequest;
import com.haloticket.media_service.dto.response.MediaInspectResponse;
import com.haloticket.media_service.dto.response.PresignUploadResponse;
import com.haloticket.media_service.service.S3StorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** API nội bộ phục vụ event-service tạo presigned URL và kiểm tra đối tượng S3 theo magic bytes. */
@RestController
@RequestMapping("/api/internal/media")
@RequiredArgsConstructor
public class InternalMediaController {

    private final S3StorageService s3StorageService;

    @PostMapping("/presign")
    public ResponseEntity<PresignUploadResponse> presignUpload(@RequestBody PresignUploadRequest request) {
        return ResponseEntity.ok(s3StorageService.generatePresignedUpload(request));
    }

    @GetMapping("/inspect")
    public ResponseEntity<MediaInspectResponse> inspectObject(@RequestParam String key) {
        return ResponseEntity.ok(s3StorageService.inspectObject(key));
    }
}
