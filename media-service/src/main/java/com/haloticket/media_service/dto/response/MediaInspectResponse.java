package com.haloticket.media_service.dto.response;

/** Kết quả kiểm tra đối tượng S3 bằng magic bytes thực tế. */
public record MediaInspectResponse(
        boolean exists,
        String objectKey,
        String publicUrl,
        Long contentLength,
        String detectedMimeType,
        boolean validImage,
        Integer width,
        Integer height
) {}
