package com.haloticket.media_service.service;

import com.haloticket.media_service.dto.request.PresignUploadRequest;
import com.haloticket.media_service.dto.response.FileUploadResponse;
import com.haloticket.media_service.dto.response.MediaInspectResponse;
import com.haloticket.media_service.dto.response.PresignUploadResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.UUID;

/**
 * Lưu và xóa ảnh trên AWS S3 (hoặc dịch vụ tương thích), trả về URL công khai của tệp.
 * Tên bucket và vùng có thể bị ghi đè bởi system property {@code AWS_S3_BUCKET} và {@code AWS_REGION}.
 */
@Service
@Slf4j
public class S3StorageService {

    /** Loại nội dung ảnh được nhận và phần mở rộng tương ứng; phần mở rộng luôn suy từ loại nội dung, không lấy từ tên tệp của client. */
    private static final Map<String, String> ALLOWED_IMAGE_TYPES = Map.of(
            "image/jpeg", ".jpg",
            "image/jpg", ".jpg",
            "image/png", ".png",
            "image/webp", ".webp",
            "image/gif", ".gif",
            "image/svg+xml", ".svg");

    private static final Map<String, String> ALLOWED_RASTER_IMAGE_TYPES = Map.of(
            "image/jpeg", ".jpg",
            "image/jpg", ".jpg",
            "image/png", ".png",
            "image/webp", ".webp");

    private static final long MAX_PRESIGN_BYTES = 5_242_880L;
    private static final long PRESIGN_TTL_SECONDS = 600L;

    /** Thư mục mặc định khi client không gửi hoặc gửi giá trị không hợp lệ. */
    private static final String DEFAULT_FOLDER = "media";

    /** Tối đa 3 đoạn chữ, số, gạch dưới, gạch ngang ngăn cách bằng dấu gạch chéo. */
    private static final Pattern SAFE_FOLDER = Pattern.compile("[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+){0,2}");

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;

    public S3StorageService(S3Client s3Client) {
        this(s3Client, null);
    }

    @Autowired
    public S3StorageService(S3Client s3Client, ObjectProvider<S3Presigner> s3PresignerProvider) {
        this.s3Client = s3Client;
        this.s3Presigner = s3PresignerProvider != null ? s3PresignerProvider.getIfAvailable() : null;
    }

    @Value("${aws.s3.bucket:haloticket-media-bucket}")
    private String bucketName;

    @Value("${aws.s3.region:ap-southeast-1}")
    private String region;

    @Value("${aws.s3.endpoint:}")
    private String endpoint;

    /**
     * Tải tệp ảnh multipart lên S3 với tên ngẫu nhiên (UUID) giữ phần mở rộng gốc, đặt trong thư mục chỉ định.
     *
     * @param file tệp ảnh; phải không rỗng và có loại nội dung bắt đầu bằng {@code image/}
     * @param folder thư mục đích; trống thì dùng {@code media}
     * @return thông tin tệp đã tải lên
     * @throws IllegalArgumentException khi tệp rỗng hoặc không phải ảnh
     * @throws RuntimeException khi tải lên S3 thất bại
     */
    public FileUploadResponse uploadImage(MultipartFile file, String folder) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File upload cannot be empty");
        }

        String contentType = file.getContentType() == null ? null : file.getContentType().toLowerCase(Locale.ROOT);
        String extension = contentType == null ? null : ALLOWED_IMAGE_TYPES.get(contentType);
        if (extension == null) {
            throw new IllegalArgumentException("Only image files (JPG, PNG, WEBP, GIF, SVG) are allowed");
        }

        String folderPrefix = sanitizeFolder(folder);
        String fileName = UUID.randomUUID() + extension;
        String key = folderPrefix + "/" + fileName;

        String actualBucket = System.getProperty("AWS_S3_BUCKET", bucketName);

        try (InputStream inputStream = file.getInputStream()) {
            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(actualBucket)
                    .key(key)
                    .contentType(contentType)
                    .build();

            s3Client.putObject(putObjectRequest, RequestBody.fromInputStream(inputStream, file.getSize()));

            String fileUrl = buildPublicUrl(actualBucket, key);
            log.info("Successfully uploaded file to AWS S3: {}", fileUrl);

            return FileUploadResponse.builder()
                    .imageUrl(fileUrl)
                    .fileName(key)
                    .fileSize(file.getSize())
                    .contentType(contentType)
                    .build();

        } catch (Exception e) {
            log.error("Failed to upload image file to AWS S3 (Bucket: {}): {}", actualBucket, e.getMessage(), e);
            throw new RuntimeException("AWS S3 Upload Error (" + actualBucket + "): " + e.getMessage(), e);
        }
    }

    /**
     * Giải mã ảnh Base64 dạng data URL và tải lên S3 với tên ngẫu nhiên; phần mở rộng suy từ loại nội dung (mặc định {@code .jpg}).
     *
     * @param base64Data chuỗi {@code data:image/...;base64,...}
     * @param folder thư mục đích; trống thì dùng {@code media}
     * @return thông tin tệp đã tải lên
     * @throws IllegalArgumentException khi dữ liệu không phải data URL ảnh
     * @throws RuntimeException khi giải mã hoặc tải lên thất bại
     */
    public FileUploadResponse uploadBase64Image(String base64Data, String folder) {
        if (base64Data == null || !base64Data.startsWith("data:image/")) {
            throw new IllegalArgumentException("Invalid Base64 image data");
        }

        String actualBucket = System.getProperty("AWS_S3_BUCKET", bucketName);

        try {
            String[] parts = base64Data.split(",");
            String header = parts[0];
            String data = parts[1];

            String contentType = header.substring(header.indexOf(":") + 1, header.indexOf(";")).toLowerCase(Locale.ROOT);
            String extension = ALLOWED_IMAGE_TYPES.get(contentType);
            if (extension == null) {
                throw new IllegalArgumentException("Only image files (JPG, PNG, WEBP, GIF, SVG) are allowed");
            }

            byte[] imageBytes = Base64.getDecoder().decode(data);
            String folderPrefix = sanitizeFolder(folder);
            String fileName = UUID.randomUUID() + extension;
            String key = folderPrefix + "/" + fileName;

            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(actualBucket)
                    .key(key)
                    .contentType(contentType)
                    .build();

            s3Client.putObject(putObjectRequest, RequestBody.fromInputStream(new ByteArrayInputStream(imageBytes), imageBytes.length));

            String fileUrl = buildPublicUrl(actualBucket, key);
            log.info("Successfully uploaded Base64 image to AWS S3: {}", fileUrl);

            return FileUploadResponse.builder()
                    .imageUrl(fileUrl)
                    .fileName(key)
                    .fileSize((long) imageBytes.length)
                    .contentType(contentType)
                    .build();

        } catch (Exception e) {
            log.error("Failed to upload Base64 image to AWS S3 (Bucket: {}): {}", actualBucket, e.getMessage(), e);
            throw new RuntimeException("AWS S3 Base64 Upload Error (" + actualBucket + "): " + e.getMessage(), e);
        }
    }

    /**
     * Xóa một đối tượng trên S3; bỏ qua nếu khóa rỗng.
     *
     * @param fileKey khóa đối tượng trong bucket
     * @throws RuntimeException khi xóa thất bại
     */
    public void deleteFile(String fileKey) {
        if (fileKey == null || fileKey.trim().isEmpty()) return;

        String actualBucket = System.getProperty("AWS_S3_BUCKET", bucketName);

        try {
            DeleteObjectRequest deleteObjectRequest = DeleteObjectRequest.builder()
                    .bucket(actualBucket)
                    .key(fileKey)
                    .build();

            s3Client.deleteObject(deleteObjectRequest);
            log.info("Deleted file from AWS S3: {}", fileKey);
        } catch (Exception e) {
            log.error("Failed to delete AWS S3 file ({}): {}", fileKey, e.getMessage());
            throw new RuntimeException("AWS S3 Delete Error: " + e.getMessage(), e);
        }
    }

    /**
     * Chuẩn hóa tên thư mục đích: chỉ nhận tối đa 3 đoạn gồm chữ, số, gạch dưới và gạch ngang, ngăn cách bằng dấu gạch chéo.
     * Giá trị trống hoặc không hợp lệ (có {@code ..}, ký tự lạ, bắt đầu bằng gạch chéo) thì dùng {@code media}, để client không chọn
     * được vị trí lưu tùy ý trong bucket.
     *
     * @param folder thư mục do client gửi, có thể {@code null}
     * @return tên thư mục an toàn
     */
    static String sanitizeFolder(String folder) {
        if (folder == null) return DEFAULT_FOLDER;
        String trimmed = folder.trim();
        return SAFE_FOLDER.matcher(trimmed).matches() ? trimmed : DEFAULT_FOLDER;
    }

    /**
     * Dựng URL công khai của đối tượng: dạng {@code endpoint/bucket/key} khi có endpoint tùy chỉnh,
     * ngược lại dạng {@code https://bucket.s3.vùng.amazonaws.com/key}.
     *
     * @param bucket tên bucket
     * @param key khóa đối tượng
     * @return URL của tệp
     */
    /**
     * Tạo URL PUT ký sẵn trên S3 (thời hạn 10 phút) cho ảnh raster JPEG/PNG/WebP tối đa 5 MB.
     */
    public PresignUploadResponse generatePresignedUpload(PresignUploadRequest request) {
        if (s3Presigner == null) {
            throw new IllegalStateException("S3Presigner is not configured");
        }
        if (request == null || request.contentType() == null || request.contentType().isBlank()) {
            throw new IllegalArgumentException("Content-Type is required");
        }
        String normalizedType = request.contentType().trim().toLowerCase(Locale.ROOT);
        String extension = ALLOWED_RASTER_IMAGE_TYPES.get(normalizedType);
        if (extension == null) {
            throw new IllegalArgumentException("Only raster images (JPG, PNG, WEBP) are allowed for presign");
        }
        if (request.contentLength() != null && (request.contentLength() <= 0 || request.contentLength() > MAX_PRESIGN_BYTES)) {
            throw new IllegalArgumentException("File size must be between 1 byte and 5 MB");
        }

        String folderPrefix = sanitizeFolder(request.folder());
        String key = folderPrefix + "/" + UUID.randomUUID() + extension;
        String actualBucket = System.getProperty("AWS_S3_BUCKET", bucketName);

        PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(actualBucket)
                .key(key)
                .contentType(normalizedType)
                .build();
        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(PRESIGN_TTL_SECONDS))
                .putObjectRequest(putRequest)
                .build();
        PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);

        return new PresignUploadResponse(
                key,
                presigned.url().toString(),
                buildPublicUrl(actualBucket, key),
                Map.of("Content-Type", normalizedType),
                PRESIGN_TTL_SECONDS,
                normalizedType
        );
    }

    /**
     * Kiểm tra đối tượng đã tải lên S3 bằng kích thước và chữ ký byte thực tế (magic bytes).
     */
    public MediaInspectResponse inspectObject(String key) {
        if (key == null || key.isBlank() || key.contains("..") || key.startsWith("/")) {
            throw new IllegalArgumentException("Invalid object key");
        }
        String cleanKey = key.trim();
        String actualBucket = System.getProperty("AWS_S3_BUCKET", bucketName);
        try {
            HeadObjectResponse head = s3Client.headObject(HeadObjectRequest.builder()
                    .bucket(actualBucket)
                    .key(cleanKey)
                    .build());
            long size = head.contentLength() != null ? head.contentLength() : 0L;
            String publicUrl = buildPublicUrl(actualBucket, cleanKey);
            if (size <= 0 || size > MAX_PRESIGN_BYTES) {
                return new MediaInspectResponse(true, cleanKey, publicUrl, size, null, false, null, null);
            }
            byte[] bytes;
            try (ResponseInputStream<GetObjectResponse> objStream = s3Client.getObject(GetObjectRequest.builder()
                    .bucket(actualBucket)
                    .key(cleanKey)
                    .build())) {
                bytes = readBounded(objStream, (int) MAX_PRESIGN_BYTES + 1);
            }
            if (bytes.length == 0 || bytes.length > MAX_PRESIGN_BYTES) {
                return new MediaInspectResponse(true, cleanKey, publicUrl, (long) bytes.length, null, false, null, null);
            }
            String detectedMime = detectRasterMime(bytes);
            if (detectedMime == null) {
                return new MediaInspectResponse(true, cleanKey, publicUrl, (long) bytes.length, null, false, null, null);
            }
            Integer width = null;
            Integer height = null;
            boolean decodable = true;
            if (!"image/webp".equals(detectedMime)) {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
                if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
                    decodable = false;
                } else {
                    width = img.getWidth();
                    height = img.getHeight();
                }
            }
            return new MediaInspectResponse(true, cleanKey, publicUrl, (long) bytes.length, detectedMime, decodable, width, height);
        } catch (NoSuchKeyException missing) {
            return new MediaInspectResponse(false, cleanKey, null, null, null, false, null, null);
        } catch (S3Exception s3Ex) {
            if (s3Ex.statusCode() == 404) {
                return new MediaInspectResponse(false, cleanKey, null, null, null, false, null, null);
            }
            throw new RuntimeException("AWS S3 Inspect Error: " + s3Ex.getMessage(), s3Ex);
        } catch (Exception e) {
            throw new RuntimeException("AWS S3 Inspect Error: " + e.getMessage(), e);
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                return new byte[maxBytes];
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    static String detectRasterMime(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89
                && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return "image/png";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private String buildPublicUrl(String bucket, String key) {
        String actualRegion = System.getProperty("AWS_REGION", region);
        if (endpoint != null && !endpoint.trim().isEmpty()) {
            String cleanEndpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
            return cleanEndpoint + "/" + bucket + "/" + key;
        }
        return String.format("https://%s.s3.%s.amazonaws.com/%s", bucket, actualRegion, key);
    }
}
