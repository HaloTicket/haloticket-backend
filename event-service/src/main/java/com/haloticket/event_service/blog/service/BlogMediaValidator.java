package com.haloticket.event_service.blog.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;

/**
 * Kiểm tra tệp ảnh Blog dựa trên kích thước và chữ ký byte thực tế (magic bytes), không tin tên tệp hay Content-Type từ client.
 * Chỉ chấp nhận JPEG, PNG, WEBP và GIF; từ chối SVG, HTML, PDF và mọi tệp không phải ảnh để ngăn XSS và giả mạo định dạng.
 */
@Component
public class BlogMediaValidator {

    private static final int MAX_DIMENSION = 8192;

    @Value("${blog.media.max-size-bytes:5242880}")
    private long maxSizeBytes = 5_242_880L;

    /** Kết quả xác thực ảnh gồm dữ liệu nhị phân, MIME thực tế và kích thước điểm ảnh (nếu đọc được). */
    public record ValidatedImage(byte[] bytes, String mimeType, String originalFilename, Integer width, Integer height) {}

    public ValidatedImage validate(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_MEDIA_EMPTY", "tệp ảnh không được để trống");
        }
        if (file.getSize() > maxSizeBytes) {
            throw new BlogException(HttpStatus.PAYLOAD_TOO_LARGE, "BLOG_MEDIA_TOO_LARGE",
                    "kích thước tệp vượt quá giới hạn " + maxSizeBytes + " byte");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_MEDIA_READ_FAILED", "không thể đọc nội dung tệp");
        }
        if (bytes.length == 0) {
            throw new BlogException(HttpStatus.BAD_REQUEST, "BLOG_MEDIA_EMPTY", "tệp ảnh không được để trống");
        }
        if (bytes.length > maxSizeBytes) {
            throw new BlogException(HttpStatus.PAYLOAD_TOO_LARGE, "BLOG_MEDIA_TOO_LARGE",
                    "kích thước tệp vượt quá giới hạn " + maxSizeBytes + " byte");
        }

        String detectedMime = detectMime(bytes);
        if (detectedMime == null) {
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_MEDIA_UNSUPPORTED_TYPE",
                    "chỉ chấp nhận ảnh hợp lệ định dạng JPEG, PNG, WEBP hoặc GIF");
        }

        Integer width = null;
        Integer height = null;
        if (!"image/webp".equals(detectedMime)) {
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
                if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
                    throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_MEDIA_CORRUPT", "dữ liệu ảnh không hợp lệ");
                }
                width = img.getWidth();
                height = img.getHeight();
            } catch (IOException e) {
                throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_MEDIA_CORRUPT", "không thể giải mã dữ liệu ảnh");
            }
        } else {
            int[] dims = parseWebpDimensions(bytes);
            if (dims != null) {
                width = dims[0];
                height = dims[1];
            }
        }

        if ((width != null && width > MAX_DIMENSION) || (height != null && height > MAX_DIMENSION)) {
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_MEDIA_DIMENSIONS_TOO_LARGE",
                    "kích thước ảnh vượt quá giới hạn cho phép");
        }

        return new ValidatedImage(bytes, detectedMime, sanitizeFilename(file.getOriginalFilename()), width, height);
    }

    static String detectMime(byte[] bytes) {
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
        if (bytes.length >= 6
                && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') {
            return "image/gif";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static int[] parseWebpDimensions(byte[] b) {
        if (b.length < 30) return null;
        if (b[12] == 'V' && b[13] == 'P' && b[14] == '8' && b[15] == 'X') {
            int w = 1 + ((b[24] & 0xFF) | ((b[25] & 0xFF) << 8) | ((b[26] & 0xFF) << 16));
            int h = 1 + ((b[27] & 0xFF) | ((b[28] & 0xFF) << 8) | ((b[29] & 0xFF) << 16));
            return new int[]{w, h};
        }
        if (b[12] == 'V' && b[13] == 'P' && b[14] == '8' && b[15] == ' ' && b.length >= 30) {
            int w = ((b[26] & 0xFF) | ((b[27] & 0xFF) << 8)) & 0x3FFF;
            int h = ((b[28] & 0xFF) | ((b[29] & 0xFF) << 8)) & 0x3FFF;
            if (w > 0 && h > 0) return new int[]{w, h};
        }
        return null;
    }

    private static String sanitizeFilename(String name) {
        if (name == null || name.isBlank()) return "image";
        String base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.replaceAll("[\\p{Cntrl}]", "").trim();
        if (base.isEmpty()) return "image";
        return base.length() > 255 ? base.substring(0, 255) : base;
    }
}
