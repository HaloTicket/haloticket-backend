package com.haloticket.event_service.blog.service;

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

/**
 * Giao tiếp giữa {@code event-service} và {@code media-service} qua API S3 dùng chung ({@code /api/media})
 * để tải lên và xóa ảnh Blog trong bucket công khai chung.
 */
public interface BlogMediaStorageClient {

    record UploadResult(String objectKey, String publicUrl) {}

    UploadResult uploadPublic(byte[] bytes, String originalFilename, String contentType, String folder);

    void delete(String objectKey);

    @Component
    class HttpBlogMediaStorageClient implements BlogMediaStorageClient {
        private record MediaUploadPayload(String imageUrl, String fileName) {}

        private final RestClient loadBalancedClient;
        private final RestClient directClient;

        @Value("${blog.media.service-url:http://MEDIA-SERVICE}")
        private String serviceUrl = "http://MEDIA-SERVICE";

        public HttpBlogMediaStorageClient(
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
            String base = serviceUrl == null ? "http://MEDIA-SERVICE" : serviceUrl.trim();
            return base.contains("localhost") || base.contains("127.0.0.1") ? directClient : loadBalancedClient;
        }

        private String baseUrl() {
            String base = serviceUrl == null ? "http://MEDIA-SERVICE" : serviceUrl.trim();
            return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }

        @Override
        public UploadResult uploadPublic(byte[] bytes, String originalFilename, String contentType, String folder) {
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
                    throw new BlogException(HttpStatus.BAD_GATEWAY, "BLOG_MEDIA_STORAGE_ERROR", "phản hồi lưu trữ không hợp lệ");
                }
                return new UploadResult(result.fileName(), result.imageUrl());
            } catch (BlogException e) {
                throw e;
            } catch (Exception e) {
                throw new BlogException(HttpStatus.SERVICE_UNAVAILABLE, "BLOG_MEDIA_STORAGE_UNAVAILABLE",
                        "không thể tải ảnh lên dịch vụ lưu trữ");
            }
        }

        @Override
        public void delete(String objectKey) {
            try {
                client().delete()
                        .uri(baseUrl() + "/api/media/delete?key={key}", objectKey)
                        .retrieve()
                        .toBodilessEntity();
            } catch (Exception e) {
                throw new BlogException(HttpStatus.SERVICE_UNAVAILABLE, "BLOG_MEDIA_STORAGE_UNAVAILABLE",
                        "không thể xóa ảnh trên dịch vụ lưu trữ");
            }
        }
    }
}
