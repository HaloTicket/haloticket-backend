package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class BlogRiskScanClient {
    static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final String url;
    private final String token;
    private final Duration timeout;

    public BlogRiskScanClient(
            @Value("${blog.risk.scan-url:http://ai-assistant-service:8089/internal/blog-content-scan}") String url,
            @Value("${authz.event-scope.internal-token:}") String token,
            @Value("${blog.risk.connect-timeout-ms:2000}") long connectTimeout,
            @Value("${blog.risk.request-timeout-ms:60000}") long requestTimeout) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.clamp(connectTimeout, 1, 10_000)))
                .build();
        this.url = url;
        this.token = token;
        this.timeout = Duration.ofMillis(Math.clamp(requestTimeout, 1, 120_000));
    }

    long leaseSeconds() {
        return timeout.toSeconds() + 30;
    }

    public JsonNode scan(String input) {
        if (token.isBlank()) throw new ScanFailure("SCAN_NOT_CONFIGURED", false);

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(input))
                    .build();
        } catch (IllegalArgumentException ex) {
            throw new ScanFailure("SCAN_NOT_CONFIGURED", false);
        }
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status == 200) return JSON.readTree(response.body());
            if (status == 403 || status == 401) throw new ScanFailure("SCAN_FORBIDDEN", false);
            if (status == 408 || status == 429 || status >= 500) throw new ScanFailure("SCAN_UNAVAILABLE", true);
            throw new ScanFailure("SCAN_REQUEST_REJECTED", false);
        } catch (TimeoutException ex) {
            pending.cancel(true);
            throw new ScanFailure("SCAN_TIMEOUT", true);
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new ScanFailure("SCAN_INTERRUPTED", true);
        } catch (ExecutionException ex) {
            throw new ScanFailure("SCAN_UNAVAILABLE", true);
        } catch (JsonProcessingException ex) {
            throw new ScanFailure("SCAN_INVALID_RESPONSE", true);
        }
    }

    static class ScanFailure extends RuntimeException {
        private final boolean retryable;

        ScanFailure(String code, boolean retryable) {
            super(code);
            this.retryable = retryable;
        }

        boolean retryable() {
            return retryable;
        }
    }
}
