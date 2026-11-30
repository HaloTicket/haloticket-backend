package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.blog.service.BlogException;
import com.haloticket.event_service.blog.service.BlogMediaValidator;
import com.haloticket.event_service.blog.service.BlogMediaValidator.ValidatedImage;
import com.haloticket.event_service.interaction.document.InteractionMediaDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.MediaInputDto;
import com.haloticket.event_service.interaction.dto.InteractionDtos.PresignReviewMediaRequest;
import com.haloticket.event_service.interaction.dto.InteractionDtos.PresignReviewMediaResponse;
import com.haloticket.event_service.interaction.dto.InteractionDtos.ReviewMediaUploadResponse;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.interaction.repository.InteractionMediaRepository;
import com.haloticket.event_service.interaction.service.MediaServiceClient.InspectResult;
import com.haloticket.event_service.interaction.service.MediaServiceClient.PresignResult;
import com.haloticket.event_service.interaction.service.MediaServiceClient.UploadResult;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.Instant;
import java.util.*;

/** Quản lý upload/presign và kiểm tra quyền sở hữu ảnh đính kèm Review. */
@Service
@RequiredArgsConstructor
public class InteractionMediaService {

    private static final long MAX_REVIEW_IMAGE_BYTES = 5_242_880L;
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of("image/jpeg", "image/jpg", "image/png", "image/webp");

    private final InteractionMediaRepository mediaRepository;
    private final MediaServiceClient mediaServiceClient;
    private final BlogMediaValidator mediaValidator;
    private final InteractionRateLimiter rateLimiter;
    private final MongoTemplate mongoTemplate;

    public PresignReviewMediaResponse presignReviewImage(String userId, PresignReviewMediaRequest request) {
        rateLimiter.checkMediaUpload(userId);
        if (request == null || request.contentType() == null || request.contentType().isBlank()) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA", "Thiếu loại tệp ảnh");
        }
        String mime = request.contentType().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_MIME_TYPES.contains(mime)) {
            throw new InteractionException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REVIEW_MEDIA",
                    "Chỉ chấp nhận ảnh định dạng JPG, PNG hoặc WebP");
        }
        Long contentLength = request.contentLength();
        if (contentLength != null && (contentLength <= 0 || contentLength > MAX_REVIEW_IMAGE_BYTES)) {
            throw new InteractionException(HttpStatus.PAYLOAD_TOO_LARGE, "INVALID_REVIEW_MEDIA",
                    "Dung lượng ảnh tối đa 5 MB");
        }

        PresignResult presign = mediaServiceClient.presign("reviews/" + safeUserSegment(userId), mime, contentLength);
        Instant now = Instant.now();
        mediaRepository.save(InteractionMediaDocument.builder()
                .ownerUserId(userId)
                .objectKey(presign.objectKey())
                .publicUrl(presign.publicUrl())
                .mimeType("image/jpg".equals(mime) ? "image/jpeg" : mime)
                .sizeBytes(contentLength)
                .status("PRESIGNED")
                .createdAt(now)
                .updatedAt(now)
                .build());

        return new PresignReviewMediaResponse(
                presign.objectKey(),
                presign.uploadUrl(),
                presign.publicUrl(),
                presign.requiredHeaders(),
                presign.expiresInSeconds()
        );
    }

    public ReviewMediaUploadResponse uploadReviewImage(String userId, MultipartFile file) {
        rateLimiter.checkMediaUpload(userId);
        ValidatedImage validated;
        try {
            validated = mediaValidator.validate(file);
        } catch (BlogException ex) {
            throw new InteractionException(
                    HttpStatus.valueOf(ex.getStatusCode().value()),
                    "INVALID_REVIEW_MEDIA",
                    ex.getDetail() != null ? ex.getDetail() : ex.getMessage());
        }
        if (!Set.of("image/jpeg", "image/png", "image/webp").contains(validated.mimeType())) {
            throw new InteractionException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REVIEW_MEDIA",
                    "Ảnh đánh giá chỉ hỗ trợ JPG, PNG hoặc WebP");
        }

        UploadResult uploaded = mediaServiceClient.upload(
                validated.bytes(),
                validated.originalFilename(),
                validated.mimeType(),
                "reviews/" + safeUserSegment(userId)
        );
        Instant now = Instant.now();
        mediaRepository.save(InteractionMediaDocument.builder()
                .ownerUserId(userId)
                .objectKey(uploaded.objectKey())
                .publicUrl(uploaded.publicUrl())
                .mimeType(validated.mimeType())
                .width(validated.width())
                .height(validated.height())
                .sizeBytes((long) validated.bytes().length)
                .status("UPLOADED")
                .createdAt(now)
                .updatedAt(now)
                .build());

        return new ReviewMediaUploadResponse(
                uploaded.objectKey(),
                "IMAGE",
                uploaded.publicUrl(),
                validated.width(),
                validated.height()
        );
    }

    public List<ReviewDocument.MediaItem> validateAndPrepareReviewMedia(
            String userId, String existingReviewId, Set<String> existingAttachedKeys, List<MediaInputDto> inputs) {
        List<ReviewDocument.MediaItem> basic = InteractionHelper.validateReviewMedia(inputs);
        if (basic.isEmpty()) {
            return List.of();
        }

        Set<String> keys = new LinkedHashSet<>();
        for (ReviewDocument.MediaItem item : basic) {
            keys.add(item.getObjectKey());
        }
        Map<String, InteractionMediaDocument> trackedByKey = new HashMap<>();
        mediaRepository.findByObjectKeyIn(keys).forEach(doc -> trackedByKey.put(doc.getObjectKey(), doc));

        List<ReviewDocument.MediaItem> prepared = new ArrayList<>(basic.size());
        Set<String> alreadyKept = existingAttachedKeys != null ? existingAttachedKeys : Set.of();

        for (ReviewDocument.MediaItem item : basic) {
            String key = item.getObjectKey();
            InteractionMediaDocument tracked = trackedByKey.get(key);
            if (tracked == null) {
                if (alreadyKept.contains(key)) {
                    prepared.add(item);
                    continue;
                }
                throw new InteractionException(HttpStatus.FORBIDDEN, "MEDIA_NOT_OWNED",
                        "Tệp ảnh chưa được xác thực tải lên từ tài khoản của bạn");
            }
            if (!userId.equals(tracked.getOwnerUserId())) {
                throw new InteractionException(HttpStatus.FORBIDDEN, "MEDIA_ACCESS_DENIED",
                        "Bạn không có quyền sử dụng tệp ảnh của người dùng khác");
            }
            if ("DELETED".equals(tracked.getStatus())) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA",
                        "Tệp ảnh đã bị xóa");
            }
            if (tracked.getAttachedReviewId() != null
                    && !tracked.getAttachedReviewId().isBlank()
                    && !tracked.getAttachedReviewId().equals(existingReviewId)) {
                throw new InteractionException(HttpStatus.CONFLICT, "MEDIA_ALREADY_BOUND",
                        "Ảnh này đã được gắn vào một đánh giá khác");
            }
            if ("PRESIGNED".equals(tracked.getStatus())) {
                InspectResult inspected = mediaServiceClient.inspect(key);
                if (!inspected.exists() || !inspected.validImage()) {
                    throw new InteractionException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REVIEW_MEDIA",
                            "Ảnh chưa được tải lên hợp lệ hoặc không đúng định dạng ảnh");
                }
                Instant now = Instant.now();
                tracked.setStatus("UPLOADED");
                tracked.setMimeType(inspected.detectedMimeType());
                tracked.setWidth(inspected.width());
                tracked.setHeight(inspected.height());
                tracked.setSizeBytes(inspected.contentLength());
                if (inspected.publicUrl() != null && !inspected.publicUrl().isBlank()) {
                    tracked.setPublicUrl(inspected.publicUrl());
                }
                tracked.setUpdatedAt(now);
                mediaRepository.save(tracked);
            }

            prepared.add(ReviewDocument.MediaItem.builder()
                    .objectKey(key)
                    .type(item.getType())
                    .url(tracked.getPublicUrl())
                    .build());
        }
        return prepared;
    }

    public void markAttached(String reviewId, List<ReviewDocument.MediaItem> items) {
        if (reviewId == null || items == null || items.isEmpty()) return;
        List<String> keys = items.stream().map(ReviewDocument.MediaItem::getObjectKey).filter(Objects::nonNull).toList();
        if (keys.isEmpty()) return;
        mongoTemplate.updateMulti(
                Query.query(Criteria.where("objectKey").in(keys)),
                new Update().set("status", "ATTACHED")
                        .set("attachedReviewId", reviewId)
                        .set("updatedAt", Instant.now()),
                InteractionMediaDocument.class
        );
    }

    static String safeUserSegment(String userId) {
        if (userId == null || userId.isBlank()) return "anon";
        String cleaned = userId.replaceAll("[^A-Za-z0-9_-]", "");
        if (cleaned.isBlank()) return "user";
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
