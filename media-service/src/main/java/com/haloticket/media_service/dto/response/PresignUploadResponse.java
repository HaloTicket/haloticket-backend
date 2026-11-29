package com.haloticket.media_service.dto.response;

import java.util.Map;

/** Phản hồi URL PUT S3 ký sẵn kèm objectKey và header bắt buộc. */
public record PresignUploadResponse(
        String objectKey,
        String uploadUrl,
        String publicUrl,
        Map<String, String> requiredHeaders,
        long expiresInSeconds,
        String contentType
) {}
