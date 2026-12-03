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
 * Kiểm tra định tuyến và bảo mật API Gateway cho toàn bộ Interaction Module (Public, Customer, Organizer, Admin).
 */
class InteractionGatewayRoutingAndSecurityTest {

    private record GatewayRoute(String id, String uri, List<PathPattern> patterns) {}

    @Test
    void interactionRoutesResolveToEventServiceAheadOfAiAssistant() throws Exception {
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

        List<String> interactionPaths = List.of(
                "/api/events/ev-1/reviews",
                "/api/events/ev-1/rating-summary",
                "/api/events/ev-1/questions",
                "/api/events/ev-1/review-eligibility",
                "/api/organizers/org-1/rating-summary",
                "/api/organizers/org-1/reviews",
                "/api/blog/posts/post-1/comments",
                "/api/me/reviews",
                "/api/me/reviews/eligible-events",
                "/api/reviews/rev-1",
                "/api/reviews/rev-1/helpful",
                "/api/comments",
                "/api/comments/c-1",
                "/api/interactions/reports",
                "/api/organizer/reviews",
                "/api/organizer/reviews/summary",
                "/api/organizer/events/ev-1/reviews",
                "/api/organizer/events/ev-1/questions",
                "/api/organizer/reviews/rev-1/reply",
                "/api/organizer/questions/q-1/reply",
                "/api/admin/interactions/reviews",
                "/api/admin/interactions/comments",
                "/api/admin/interactions/reports",
                "/api/admin/interactions/summary",
                "/api/admin/interactions/REVIEW/rev-1/hide",
                "/api/admin/reports/rep-1/resolve"
        );

        for (String path : interactionPaths) {
            GatewayRoute firstMatch = routes.stream()
                    .filter(r -> r.patterns().stream().anyMatch(p -> p.matches(PathContainer.parsePath(path))))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Không tìm thấy route cho " + path));
            assertThat(firstMatch.uri()).as("Đích định tuyến cho " + path).isEqualTo("lb://EVENT-SERVICE");
            assertThat(firstMatch.id()).isNotEqualTo("ai-assistant-service");
        }
    }

    @Test
    void interactionSecurityRulesEnforcePublicCustomerOrganizerAndAdminAccess() {
        try (var context = new AnnotationConfigApplicationContext(TestConfiguration.class, Downstream.class)) {
            WebTestClient client = WebTestClient.bindToApplicationContext(context).build();

            // Public GETs
            for (String path : List.of(
                    "/api/events/e1/reviews",
                    "/api/events/e1/rating-summary",
                    "/api/events/e1/questions",
                    "/api/organizers/org-1/rating-summary",
                    "/api/organizers/org-1/reviews",
                    "/api/blog/posts/p1/comments")) {
                assertThat(status(client, HttpMethod.GET, path, "")).as("Public GET " + path).isEqualTo(200);
            }

            // Authenticated customer endpoints (including review-eligibility)
            assertThat(status(client, HttpMethod.GET, "/api/events/e1/review-eligibility", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.GET, "/api/events/e1/review-eligibility", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.GET, "/api/me/reviews", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.GET, "/api/me/reviews", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/events/e1/reviews", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.POST, "/api/events/e1/reviews", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/comments", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.POST, "/api/comments", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/interactions/reports", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.POST, "/api/interactions/reports", "customer")).isEqualTo(200);

            // Organizer interaction endpoints
            assertThat(status(client, HttpMethod.GET, "/api/organizer/reviews", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.GET, "/api/organizer/reviews", "customer")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/organizer/reviews/r1/reply", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.POST, "/api/organizer/reviews/r1/reply", "customer")).isEqualTo(200);

            // Admin interaction endpoints
            assertThat(status(client, HttpMethod.GET, "/api/admin/interactions/reviews", "")).isEqualTo(401);
            assertThat(status(client, HttpMethod.GET, "/api/admin/interactions/reviews", "customer")).isEqualTo(403);
            assertThat(status(client, HttpMethod.GET, "/api/admin/interactions/reviews", "admin")).isEqualTo(200);
            assertThat(status(client, HttpMethod.POST, "/api/admin/reports/rep1/resolve", "customer")).isEqualTo(403);
            assertThat(status(client, HttpMethod.POST, "/api/admin/reports/rep1/resolve", "admin")).isEqualTo(200);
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
                            .claim("roles", "admin".equals(value) ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER"))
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
