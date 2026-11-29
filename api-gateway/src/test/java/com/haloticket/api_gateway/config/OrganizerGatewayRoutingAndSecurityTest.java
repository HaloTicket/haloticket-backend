package com.haloticket.api_gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
 * Kiểm tra định tuyến và bảo mật API Gateway cho hồ sơ công khai Ban tổ chức và quản lý Ban tổ chức.
 */
class OrganizerGatewayRoutingAndSecurityTest {

    private record GatewayRoute(String id, String uri, List<PathPattern> patterns) {}

    @Test
    void organizerRoutesResolveToEventServiceAheadOfAiAssistant() throws Exception {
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

        List<String> organizerPaths = List.of(
                "/api/organizers/directory",
                "/api/organizers/genzania-entertainment/follow",
                "/api/organizers/genzania-entertainment/profile",
                "/api/organizers/org-123/events",
                "/api/organizer/organizations",
                "/api/organizer/organizations/org-123",
                "/api/organizer/organizations/org-123/members",
                "/api/organizer/organizations/org-123/members/mem-1"
        );

        for (String path : organizerPaths) {
            GatewayRoute firstMatch = routes.stream()
                    .filter(r -> r.patterns().stream().anyMatch(p -> p.matches(PathContainer.parsePath(path))))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Không tìm thấy route cho " + path));
            assertThat(firstMatch.uri()).isEqualTo("lb://EVENT-SERVICE");
            assertThat(firstMatch.id()).startsWith("event-service-organizers-");
        }
    }

    @Test
    void organizerSecurityRulesEnforcePublicGetAndAuthenticatedManagement() {
        try (var context = new AnnotationConfigApplicationContext(TestConfiguration.class, Downstream.class)) {
            WebTestClient client = WebTestClient.bindToApplicationContext(context).build();

            assertThat(status(client, HttpMethod.GET, "/api/organizers/genzania/profile", "")).isEqualTo(200);
            assertThat(status(client, HttpMethod.GET, "/api/organizers/genzania/events", "")).isEqualTo(200);
            assertThat(status(client, HttpMethod.GET, "/api/organizers/directory", "")).isEqualTo(200);
            assertThat(status(client, HttpMethod.GET, "/api/organizers/genzania/follow", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.PUT, "/api/organizers/genzania/follow", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.DELETE, "/api/organizers/genzania/follow", "customer")).isEqualTo(200);

            assertThat(status(client, HttpMethod.GET, "/api/organizer/organizations", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.POST, "/api/organizer/organizations", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.PATCH, "/api/organizer/organizations/org-1", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.DELETE, "/api/organizer/organizations/org-1/members/m1", "")).isEqualTo(401);

            assertThat(status(client, HttpMethod.GET, "/api/organizer/organizations", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/organizer/organizations", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.PATCH, "/api/organizer/organizations/org-1", "customer")).isEqualTo(200);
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
    static class TestConfiguration {
        @Bean
        SecurityWebFilterChain security(ServerHttpSecurity http) {
            var config = new SecurityConfig() {
                @Override
                ReactiveJwtDecoder jwtDecoder() {
                    return value -> Mono.just(Jwt.withTokenValue(value).header("alg", "none").subject("test")
                            .claim("roles", List.of("ROLE_USER"))
                            .build());
                }
            };
            ReflectionTestUtils.setField(config, "allowedOrigins", "http://localhost:5173");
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
