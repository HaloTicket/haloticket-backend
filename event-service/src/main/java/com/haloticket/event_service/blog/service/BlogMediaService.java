package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.dto.BlogDtos.MediaUploadResponse;
import com.haloticket.event_service.blog.dto.BlogDtos.MediaUrlResponse;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.Media;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel.MediaStatus;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.repository.BlogMediaRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.blog.service.BlogMediaStorageClient.UploadResult;
import com.haloticket.event_service.blog.service.BlogMediaValidator.ValidatedImage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Quản lý vòng đời media của Blog trên S3 công khai dùng chung qua {@code media-service}:
 * <ul>
 *   <li>Xác thực định dạng thực tế (magic bytes), kích thước và quyền sở hữu trước khi tải lên S3.</li>
 *   <li>Lưu {@code objectKey} vào {@code blog_media} và dựng URL công khai S3 cho cả bản nháp lẫn bài đã xuất bản.</li>
 *   <li>Không bao giờ xóa ảnh còn được bất kỳ phiên bản nào (kể cả phiên bản lịch sử) tham chiếu.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BlogMediaService {
    private static final List<String> ALLOWED_KEY_PREFIXES = List.of(
            "blog/private/", "blog/covers/", "blog/content/", "blog/thumbnails/");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BlogMediaRepository media;
    private final BlogPostRepository posts;
    private final BlogRevisionRepository revisions;
    private final BlogAuthorization authorization;
    private final BlogMediaValidator validator;
    private final BlogMediaStorageClient storage;

    @Value("${blog.media.public-base-url:}")
    private String publicBaseUrl = "";

    @Value("${aws.s3.bucket:haloticket-media-bucket}")
    private String s3Bucket = "haloticket-media-bucket";

    @Value("${aws.s3.region:ap-southeast-1}")
    private String s3Region = "ap-southeast-1";

    @Value("${aws.s3.endpoint:}")
    private String s3Endpoint = "";

    /**
     * Tải ảnh mới lên S3 công khai dùng chung cho BTC (đủ điều kiện hoặc có quyền {@code BLOG_MANAGE} trên ít nhất một sự kiện) hoặc Admin.
     */
    @Transactional
    public MediaUploadResponse upload(BlogActor actor, boolean adminApi, MultipartFile file, String kind) {
        if (!adminApi && !actor.eligibleOrganizer() && authorization.manageableEventIds(actor).isEmpty()) {
            throw new BlogException(HttpStatus.FORBIDDEN, "BLOG_ORGANIZER_NOT_ELIGIBLE");
        }
        ValidatedImage image = validator.validate(file);
        String folder = "cover".equalsIgnoreCase(kind) || "covers".equalsIgnoreCase(kind) ? "blog/covers" : "blog/content";
        UploadResult uploaded = storage.uploadPublic(image.bytes(), image.originalFilename(), image.mimeType(), folder);

        Media row = new Media();
        row.setObjectKey(uploaded.objectKey());
        row.setOriginalFilename(image.originalFilename());
        row.setMimeType(image.mimeType());
        row.setFileSize((long) image.bytes().length);
        row.setWidth(image.width());
        row.setHeight(image.height());
        row.setUploadedBy(actor.userId());
        row.setStatus(MediaStatus.READY);
        row = media.save(row);

        return new MediaUploadResponse(row.getId(), uploaded.publicUrl(), row.getMimeType(),
                row.getFileSize(), row.getWidth(), row.getHeight(), row.getOriginalFilename(), null);
    }

    /**
     * Trả về URL S3 công khai cho một media cụ thể trong luồng soạn thảo/quản trị; kiểm tra chủ sở hữu hoặc quyền Admin.
     */
    @Transactional(readOnly = true)
    public MediaUrlResponse managementUrl(BlogActor actor, boolean adminApi, String mediaId) {
        Media row = media.findById(mediaId)
                .filter(m -> m.getStatus() == MediaStatus.READY && isAllowedKey(m.getObjectKey()))
                .orElseThrow(() -> new BlogException(HttpStatus.NOT_FOUND, "BLOG_MEDIA_NOT_FOUND"));
        if (!adminApi && !actor.userId().equals(row.getUploadedBy()) && !canOrganizerReadMedia(actor, mediaId)) {
            throw new BlogException(HttpStatus.NOT_FOUND, "BLOG_MEDIA_NOT_FOUND");
        }
        return new MediaUrlResponse(row.getId(), resolvePublicUrl(row.getObjectKey()), null);
    }

    /**
     * Tạo bản đồ {@code mediaId -> URL S3 công khai} cho khu vực quản trị khi mở bản nháp hoặc kiểm duyệt.
     */
    @Transactional(readOnly = true)
    public Map<String, String> managementUrls(Collection<String> ids) {
        return resolveUrls(ids);
    }

    /**
     * Kiểm tra toàn bộ {@code mediaId} mà phiên bản tham chiếu đều tồn tại, ở trạng thái {@code READY} và thuộc người tải hợp lệ.
     */
    public void requireUsable(Collection<String> ids, Set<String> allowedUploaders) {
        if (ids.isEmpty()) return;
        Map<String, Media> found = new HashMap<>();
        media.findAllById(ids).forEach(m -> found.put(m.getId(), m));
        List<String> bad = ids.stream().filter(id -> {
            Media m = found.get(id);
            return m == null || m.getStatus() != MediaStatus.READY
                    || (allowedUploaders != null && !allowedUploaders.contains(m.getUploadedBy()));
        }).toList();
        if (!bad.isEmpty()) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_MEDIA_INVALID", "media không hợp lệ: " + bad);
    }

    /**
     * Trả về URL S3 công khai cho media {@code READY}; khóa không hợp lệ (ví dụ {@code blog/temp/}) bị loại bỏ.
     */
    public Map<String, String> publicUrls(Collection<String> ids) {
        return resolveUrls(ids);
    }

    private Map<String, String> resolveUrls(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<String, String> urls = new LinkedHashMap<>();
        for (Media m : media.findAllById(ids)) {
            if (m.getStatus() == MediaStatus.READY && isAllowedKey(m.getObjectKey())) {
                urls.put(m.getId(), resolvePublicUrl(m.getObjectKey()));
            }
        }
        return urls;
    }

    private String resolvePublicUrl(String objectKey) {
        if (objectKey.startsWith("http://") || objectKey.startsWith("https://")) {
            return objectKey;
        }
        String base = publicBaseUrl == null ? "" : publicBaseUrl.trim();
        if (!base.isEmpty()) {
            String root = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
            return root + "/" + objectKey;
        }
        String endpoint = s3Endpoint == null ? "" : s3Endpoint.trim();
        if (!endpoint.isEmpty()) {
            String cleanEndpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
            return cleanEndpoint + "/" + s3Bucket + "/" + objectKey;
        }
        return String.format("https://%s.s3.%s.amazonaws.com/%s", s3Bucket, s3Region, objectKey);
    }

    /**
     * Kiểm tra {@code mediaId} còn được tham chiếu bởi bất kỳ phiên bản nào (kể cả phiên bản lịch sử đã xuất bản {@code SUPERSEDED}
     * hoặc {@code APPROVED}) để bảo đảm không bao giờ xóa nhầm tài nguyên dùng chung.
     */
    public boolean isReferencedByAnyRevision(String mediaId) {
        if (revisions.existsByCoverMediaId(mediaId)) return true;
        for (BlogRevision rev : revisions.findByContentJsonContaining(mediaId)) {
            if (revisionReferencesMedia(rev, mediaId)) return true;
        }
        return false;
    }

    /**
     * Dọn dẹp media mồ côi quá thời gian an toàn: chỉ xóa khi KHÔNG còn phiên bản nào (kể cả lịch sử đã xuất bản) tham chiếu.
     *
     * @return số lượng media đã dọn dẹp
     */
    @Transactional
    public int cleanupUnreferencedMedia(Duration gracePeriod) {
        LocalDateTime cutoff = LocalDateTime.now().minus(gracePeriod);
        int deleted = 0;
        for (Media candidate : media.findByStatusAndCreatedAtBefore(MediaStatus.READY, cutoff)) {
            if (isReferencedByAnyRevision(candidate.getId())) continue;
            try {
                storage.delete(candidate.getObjectKey());
                candidate.setStatus(MediaStatus.DELETED);
                media.save(candidate);
                deleted++;
            } catch (Exception e) {
                log.warn("Không thể dọn dẹp media mồ côi {}: {}", candidate.getId(), e.getMessage());
            }
        }
        return deleted;
    }

    private boolean canOrganizerReadMedia(BlogActor actor, String mediaId) {
        Set<String> postIds = new LinkedHashSet<>();
        for (BlogRevision rev : revisions.findByCoverMediaId(mediaId)) {
            postIds.add(rev.getPostId());
        }
        for (BlogRevision rev : revisions.findByContentJsonContaining(mediaId)) {
            if (revisionReferencesMedia(rev, mediaId)) postIds.add(rev.getPostId());
        }
        if (postIds.isEmpty()) return false;
        for (BlogPost post : posts.findAllById(postIds)) {
            if (post.getDeletedAt() != null) continue;
            try {
                authorization.requireVisible(post, actor);
                return true;
            } catch (BlogException ignored) {
                // tiếp tục kiểm tra bài viết khác nếu có
            }
        }
        return false;
    }

    static boolean revisionReferencesMedia(BlogRevision rev, String mediaId) {
        if (mediaId == null || rev == null) return false;
        if (mediaId.equals(rev.getCoverMediaId())) return true;
        String json = rev.getContentJson();
        if (json == null || !json.contains(mediaId)) return false;
        try {
            Object parsed = JSON.readValue(json, Object.class);
            Set<String> ids = new HashSet<>();
            collectMediaIds(parsed, ids);
            return ids.contains(mediaId);
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static void collectMediaIds(Object node, Set<String> ids) {
        if (node instanceof Map<?, ?> m) {
            if ("image".equals(m.get("type")) && m.get("attrs") instanceof Map<?, ?> a && a.get("mediaId") instanceof String id) {
                ids.add(id);
            }
            m.values().forEach(v -> collectMediaIds(v, ids));
        } else if (node instanceof List<?> l) {
            l.forEach(v -> collectMediaIds(v, ids));
        }
    }

    private static boolean isAllowedKey(String key) {
        return key != null && !key.contains("..") && !key.startsWith("/")
                && ALLOWED_KEY_PREFIXES.stream().anyMatch(key::startsWith);
    }
}
