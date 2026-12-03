package com.haloticket.api_gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kiểm tra thứ tự định tuyến Blog trong API Gateway (phải đứng trước route ai-assistant-service dùng chung)
 * và quy tắc bảo mật cho các nhóm đường dẫn công khai, BTC và Admin của Blog.
 */
class BlogGatewayRoutingAndSecurityTest {

    private record GatewayRoute(String id, String uri, List<PathPattern> patterns) {}

    @Test
    void blogRoutesResolveToEventServiceAheadOfGenericAiAssistantRoute() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"));
        for (PropertySource<?> source : sources) env.getPropertySources().addLast(source);

        PathPatternParser parser = new PathPatternParser();
        List<GatewayRoute> routes = new ArrayList<>();
        for (int i = 0; env.getProperty("spring.cloud.gateway.routes[" + i + "].id") != null; i++) {
            String id = env.getProperty("spring.cloud.gateway.routes[" + i + "].id");
            String uri = env.getProperty("spring.cloud.gateway.routes[" + i + "].uri");
            List<PathPattern> patterns = new ArrayList<>();
            for (int p = 0; env.getProperty("spring.cloud.gateway.routes[" + i + "].predicates[" + p + "]") != null; p++) {
                String predicate = env.getProperty("spring.cloud.gateway.routes[" + i + "].predicates[" + p + "]");
                if (predicate != null && predicate.startsWith("Path=")) {
                    for (String raw : predicate.substring(5).split(",")) {
                        patterns.add(parser.parse(raw.trim()));
                    }
                }
            }
            routes.add(new GatewayRoute(id, uri, patterns));
        }

        List<String> blogPaths = List.of(
                "/api/blog/categories",
                "/api/blog/tags",
                "/api/blog/posts",
                "/api/blog/posts/dem-nhac-mua-thu",
                "/api/blog/posts/dem-nhac-mua-thu/views",
                "/api/organizer/blog/posts",
                "/api/organizer/blog/posts/p1",
                "/api/organizer/blog/posts/p1/submit",
                "/api/organizer/blog/tags",
                "/api/organizer/blog/media",
                "/api/organizer/blog/media/m1/url",
                "/api/admin/blog/posts",
                "/api/admin/blog/posts/p1/publish",
                "/api/admin/blog/media",
                "/api/admin/blog/media/m1/url",
                "/api/admin/blog/moderation",
                "/api/admin/blog/moderation/r1/approve",
                "/api/admin/blog/moderation/r1/risk",
                "/api/admin/blog/categories",
                "/api/admin/blog/categories/c1",
                "/api/admin/blog/tags",
                "/api/admin/blog/tags/t1"
        );

        for (String path : blogPaths) {
            GatewayRoute firstMatch = routes.stream()
                    .filter(r -> r.patterns().stream().anyMatch(p -> p.matches(PathContainer.parsePath(path))))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Không tìm thấy route cho " + path));
            assertThat(firstMatch.uri()).as("Đích định tuyến cho " + path).isEqualTo("lb://EVENT-SERVICE");
            assertThat(firstMatch.id()).as("Route khớp đầu tiên cho " + path).startsWith("event-service-blog-");
        }

        // Các đường dẫn AI assistant cũ vẫn khớp về ai-assistant-service
        for (String aiPath : List.of("/api/organizer/agent-chat", "/api/admin/risk-scoring")) {
            GatewayRoute firstMatch = routes.stream()
                    .filter(r -> r.patterns().stream().anyMatch(p -> p.matches(PathContainer.parsePath(aiPath))))
                    .findFirst()
                    .orElseThrow();
            assertThat(firstMatch.id()).isEqualTo("ai-assistant-service");
        }
    }

    @Test
    void blogSecurityRulesEnforcePublicGetOrganizerAuthAndAdminRole() {
        try (var context = new AnnotationConfigApplicationContext(TestConfiguration.class, Downstream.class)) {
            WebTestClient client = WebTestClient.bindToApplicationContext(context).build();

            // Công khai chỉ cho phép GET đọc nội dung/ảnh đã xuất bản và POST ghi nhận lượt xem
            for (String path : List.of("/api/blog/categories", "/api/blog/tags", "/api/blog/posts",
                    "/api/blog/posts/bai-viet-1")) {
                assertThat(status(client, HttpMethod.GET, path, "")).as("GET ẩn danh " + path).isEqualTo(200);
                assertThat(status(client, HttpMethod.GET, path, "customer")).as("GET customer " + path).isEqualTo(200);
            }
            assertThat(status(client, HttpMethod.POST, "/api/blog/posts/bai-viet-1/views", "")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/blog/posts", "")).isEqualTo(401);

            // BTC yêu cầu đăng nhập ở gateway
            for (String path : List.of("/api/organizer/blog/posts", "/api/organizer/blog/posts/p1/submit", "/api/organizer/blog/media")) {
                assertThat(status(client, HttpMethod.GET, path, "")).isEqualTo(401);
                assertThat(status(client, HttpMethod.POST, path, "")).isEqualTo(401);
                assertThat(status(client, HttpMethod.GET, path, "customer")).isEqualTo(200);
                assertThat(status(client, HttpMethod.POST, path, "customer")).isEqualTo(200);
            }

            // Admin yêu cầu ROLE_ADMIN ở gateway
            for (String path : List.of("/api/admin/blog/posts", "/api/admin/blog/media", "/api/admin/blog/moderation",
                    "/api/admin/blog/moderation/r1/approve", "/api/admin/blog/moderation/r1/risk",
                    "/api/admin/blog/categories", "/api/admin/blog/tags")) {
                assertThat(status(client, HttpMethod.GET, path, "")).isEqualTo(401);
                assertThat(status(client, HttpMethod.GET, path, "customer")).isEqualTo(403);
                assertThat(status(client, HttpMethod.POST, path, "customer")).isEqualTo(403);
                assertThat(status(client, HttpMethod.GET, path, "admin")).isEqualTo(200);
                assertThat(status(client, HttpMethod.POST, path, "admin")).isEqualTo(200);
                assertThat(status(client, HttpMethod.POST, path, "admin-pending")).isEqualTo(403);
                assertThat(status(client, HttpMethod.POST, path, "admin-suspended")).isEqualTo(403);
            }
        }
    }

    @Test
    void blogRiskScannerIsNotExposedOnTheGateway() {
        try (var context = new AnnotationConfigApplicationContext(
                TestConfiguration.class, Downstream.class, InternalPathBlockFilter.class)) {
            WebTestClient client = WebTestClient.bindToApplicationContext(context).build();
            assertThat(status(client, HttpMethod.POST, "/internal/blog-content-scan", "admin")).isEqualTo(404);
        }
    }

    private static int status(WebTestClient client, HttpMethod method, String path, String token) {
        var request = client.method(method).uri(path);
        if (!token.isEmpty()) request.headers(h -> h.setBearerAuth(token));
        if (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH) request.bodyValue(Map.of());
        return request.exchange().returnResult(String.class).getStatus().value();
    }

    @Configuration
    @EnableWebFlux
    @EnableWebFluxSecurity
    @Import(AdminAccessTestProvider.class)
    static class TestConfiguration {
        @Bean
        SecurityWebFilterChain security(ServerHttpSecurity http, AdminAccessTestProvider provider) {
            var config = new SecurityConfig() {
                @Override
                ReactiveJwtDecoder jwtDecoder() {
                    return value -> Mono.just(Jwt.withTokenValue(value).header("alg", "none").subject("test")
                            .claim("roles", value.startsWith("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER"))
                            .build());
                }
            };
            ReflectionTestUtils.setField(config, "allowedOrigins", "http://localhost:5173");
            provider.configure(config);
            return config.springSecurityFilterChain(http);
        }
    }

    @RestController
    static class Downstream {
        @RequestMapping("/**")
        String any() {
            return "ok";
        }
    }
}
