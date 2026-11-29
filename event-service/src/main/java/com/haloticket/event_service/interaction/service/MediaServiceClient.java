package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.interaction.exception.InteractionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** Giao tiếp với {@code media-service} để tạo presigned PUT URL, kiểm tra object và tải ảnh review. */
public interface MediaServiceClient {

    record PresignRequestPayload(String folder, String contentType, Long contentLength) {}

    record PresignResult(
            String objectKey,
            String uploadUrl,
            String publicUrl,
            Map<String, String> requiredHeaders,
            long expiresInSeconds,
            String contentType
    ) {}

    record InspectResult(
            boolean exists,
            String objectKey,
            String publicUrl,
            Long contentLength,
            String detectedMimeType,
            boolean validImage,
            Integer width,
            Integer height
    ) {}

    record UploadResult(String objectKey, String publicUrl) {}

    PresignResult presign(String folder, String contentType, Long contentLength);

    InspectResult inspect(String objectKey);

    UploadResult upload(byte[] bytes, String originalFilename, String contentType, String folder);

    void delete(String objectKey);

    @Component
    class HttpMediaServiceClient implements MediaServiceClient {

        private record MediaUploadPayload(String imageUrl, String fileName) {}

        private final RestClient loadBalancedClient;
        private final RestClient directClient;

        @Value("${interaction.media.service-url:${blog.media.service-url:http://MEDIA-SERVICE}}")
        private String serviceUrl = "http://MEDIA-SERVICE";

        public HttpMediaServiceClient(
                ObjectProvider<LoadBalancerInterceptor> loadBalancerInterceptorProvider,
                ObjectProvider<LoadBalancerClient> loadBalancerClientProvider) {
            this.directClient = RestClient.builder().build();
            this.loadBalancedClient = RestClient.builder()
                    .requestInterceptor((request, body, execution) -> {
                        LoadBalancerInterceptor lb = loadBalancerInterceptorProvider.getIfAvailable();
                        if (lb == null) {
                            LoadBalancerClient lbClient = loadBalancerClientProvider.getIfAvailable();
                            if (lbClient != null) {
                                lb = new LoadBalancerInterceptor(lbClient);
                            }
                        }
                        return lb != null ? lb.intercept(request, body, execution) : execution.execute(request, body);
                    })
                    .build();
        }

        private RestClient client() {
            String base = baseUrl();
            return base.contains("localhost") || base.contains("127.0.0.1") ? directClient : loadBalancedClient;
        }

        private String baseUrl() {
            String base = serviceUrl == null ? "http://MEDIA-SERVICE" : serviceUrl.trim();
            return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }

        @Override
        public PresignResult presign(String folder, String contentType, Long contentLength) {
            try {
                PresignResult result = client().post()
                        .uri(baseUrl() + "/api/internal/media/presign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(new PresignRequestPayload(folder, contentType, contentLength))
                        .retrieve()
                        .body(PresignResult.class);
                if (result == null || result.objectKey() == null || result.uploadUrl() == null) {
                    throw new InteractionException(HttpStatus.BAD_GATEWAY, "MEDIA_STORAGE_ERROR", "Phản hồi presign không hợp lệ");
                }
                return result;
            } catch (InteractionException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new InteractionException(HttpStatus.SERVICE_UNAVAILABLE, "MEDIA_STORAGE_UNAVAILABLE",
                        "Không thể kết nối dịch vụ lưu trữ ảnh");
            }
        }

        @Override
        public InspectResult inspect(String objectKey) {
            try {
                InspectResult result = client().get()
                        .uri(baseUrl() + "/api/internal/media/inspect?key={key}", objectKey)
                        .retrieve()
                        .body(InspectResult.class);
                if (result == null) {
                    throw new InteractionException(HttpStatus.BAD_GATEWAY, "MEDIA_STORAGE_ERROR", "Phản hồi kiểm tra ảnh không hợp lệ");
                }
                return result;
            } catch (InteractionException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new InteractionException(HttpStatus.SERVICE_UNAVAILABLE, "MEDIA_STORAGE_UNAVAILABLE",
                        "Không thể xác minh ảnh trên dịch vụ lưu trữ");
            }
        }

        @Override
        public UploadResult upload(byte[] bytes, String originalFilename, String contentType, String folder) {
            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            HttpHeaders partHeaders = new HttpHeaders();
            partHeaders.setContentType(MediaType.parseMediaType(contentType));
            ByteArrayResource resource = new ByteArrayResource(bytes) {
                @Override
                public String getFilename() {
                    return originalFilename;
                }
            };
            body.add("file", new HttpEntity<>(resource, partHeaders));
            body.add("folder", folder);

            try {
                MediaUploadPayload result = client().post()
                        .uri(baseUrl() + "/api/media/upload")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(body)
                        .retrieve()
                        .body(MediaUploadPayload.class);
                if (result == null || result.fileName() == null || result.fileName().isBlank()
                        || result.imageUrl() == null || result.imageUrl().isBlank()) {
                    throw new InteractionException(HttpStatus.BAD_GATEWAY, "MEDIA_STORAGE_ERROR", "Phản hồi tải ảnh không hợp lệ");
                }
                return new UploadResult(result.fileName(), result.imageUrl());
            } catch (InteractionException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new InteractionException(HttpStatus.SERVICE_UNAVAILABLE, "MEDIA_STORAGE_UNAVAILABLE",
                        "Không thể tải ảnh lên dịch vụ lưu trữ");
            }
        }

        @Override
        public void delete(String objectKey) {
            try {
                client().delete()
                        .uri(baseUrl() + "/api/media/delete?key={key}", objectKey)
                        .retrieve()
                        .toBodilessEntity();
            } catch (Exception ignored) {
                // Xóa S3 best-effort
            }
        }
    }
}
