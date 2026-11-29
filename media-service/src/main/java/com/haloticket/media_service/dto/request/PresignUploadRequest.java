package com.haloticket.media_service.dto.request;

/** Yêu cầu tạo URL PUT S3 ký sẵn (presigned upload). */
public record PresignUploadRequest(
        String folder,
        String contentType,
        Long contentLength
) {}
