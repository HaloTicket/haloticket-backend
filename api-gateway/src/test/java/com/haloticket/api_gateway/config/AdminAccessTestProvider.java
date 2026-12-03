package com.haloticket.api_gateway.config;

import com.sun.net.httpserver.HttpServer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

@TestConfiguration(proxyBeanMethods = false)
class AdminAccessTestProvider implements AutoCloseable {
    private final HttpServer server;

    AdminAccessTestProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/users/me/admin-settings/access", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            String state = switch (authorization == null ? "" : authorization) {
                case "Bearer admin", "Bearer admin-realm-only", "Bearer admin-roles-only" -> "ACTIVE";
                case "Bearer admin-pending" -> "VERIFICATION_REQUIRED";
                default -> "SUSPENDED";
            };
            byte[] body = ("{\"state\":\"" + state + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
    }

    void configure(SecurityConfig config) {
        ReflectionTestUtils.setField(config, "adminAccessServiceUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
